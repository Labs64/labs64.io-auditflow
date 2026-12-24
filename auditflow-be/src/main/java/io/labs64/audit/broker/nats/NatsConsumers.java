package io.labs64.audit.broker.nats;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import io.labs64.audit.broker.BrokerMessage;
import io.labs64.audit.broker.Destination;
import io.labs64.audit.broker.IngestConsumer;
import io.labs64.audit.broker.MessageBroker;
import io.labs64.audit.delivery.DeliveryWorker;
import io.nats.client.FetchConsumeOptions;
import io.nats.client.FetchConsumer;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamStatusCheckedException;
import io.nats.client.Message;

/**
 * The consumer stages on JetStream, each a set of threads pulling from a durable consumer that all pods share:
 * ingest (each message to {@link IngestConsumer}), delivery (batches to {@link DeliveryWorker}) and one thread per
 * retry tier that moves parked deliveries back to the delivery subject when they are due. A message is acked
 * only after it was handled; anything else is a negative ack, or the server hands it out again after the ack
 * wait.
 *
 * <p>Started and stopped with the application context; a stop lets each thread finish what it holds and
 * releases what it received but did not start.</p>
 */
class NatsConsumers implements SmartLifecycle {

    private static final Logger logger = LoggerFactory.getLogger(NatsConsumers.class);

    /** {@code auditflow.delivery.*}, as the other adapters use it. */
    record DeliverySettings(boolean enabled, int concurrency, int batchSize, Duration receiveTimeout, Duration batchWindow) {
    }

    private static final long SHUTDOWN_MILLIS = 25_000;
    private static final int INGEST_BATCH = 10;
    private static final int DELAY_BATCH = 100;
    /** How long a due delivery that could not be moved (publish failed) stays parked. */
    private static final Duration DELAY_RETRY = Duration.ofSeconds(5);

    private final NatsMessageBroker broker;
    private final NatsTopology topology;
    private final NatsBrokerProperties.Consumers settings;
    private final IngestConsumer ingestConsumer;
    private final DeliveryWorker deliveryWorker;
    private final int ingestConcurrency;
    private final DeliverySettings delivery;

    // Package-private: tests drive the poll methods directly, without the threads.
    volatile boolean running;
    private ExecutorService executor;

    NatsConsumers(NatsMessageBroker broker, NatsTopology topology, NatsBrokerProperties.Consumers settings,
                  IngestConsumer ingestConsumer, DeliveryWorker deliveryWorker, int ingestConcurrency,
                  DeliverySettings delivery) {
        this.broker = broker;
        this.topology = topology;
        this.settings = settings;
        this.ingestConsumer = ingestConsumer;
        this.deliveryWorker = deliveryWorker;
        this.ingestConcurrency = Math.max(1, ingestConcurrency);
        this.delivery = delivery;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        int deliveryThreads = delivery.enabled() ? Math.max(1, delivery.concurrency()) : 0;
        executor = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().name("nats-consumer-", 1).factory());
        for (int i = 0; i < ingestConcurrency; i++) {
            executor.submit(() -> loop("ingest", this::pollIngest));
        }
        for (int i = 0; i < deliveryThreads; i++) {
            executor.submit(() -> loop("delivery", this::pollDelivery));
        }
        for (NatsTopology.Durable tier : topology.delays()) {
            executor.submit(() -> loop(tier.name(), () -> pollDelay(tier)));
        }
        logger.info("NATS consumers started: {} on {}, {} on {}", ingestConcurrency,
                topology.names().stream(Destination.Kind.INGEST), deliveryThreads,
                topology.names().stream(Destination.Kind.DELIVERY));
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_MILLIS, TimeUnit.MILLISECONDS)) {
                logger.warn("NATS consumers did not stop within {} ms; interrupting them", SHUTDOWN_MILLIS);
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Stop early, before the web server and the beans the consumers use. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1000;
    }

    private void loop(String stage, Runnable poll) {
        long backoff = 0;
        while (running) {
            try {
                poll.run();
                backoff = 0;
            } catch (RuntimeException e) {
                topology.forget(); // e.g. the consumer was deleted: look again, and create it
                backoff = Math.min(30_000, backoff == 0 ? 1_000 : backoff * 2);
                logger.warn("NATS {} consumer failed ({}); retrying in {} ms", stage, e.getMessage(), backoff);
                if (!sleep(backoff)) {
                    return;
                }
            }
        }
    }

    // ---- ingest ---------------------------------------------------------------------------------

    void pollIngest() {
        List<Message> received = receive(topology.ingest(), INGEST_BATCH);
        long extendedAt = System.nanoTime();
        for (int i = 0; i < received.size(); i++) {
            Message m = received.get(i);
            if (!running) {
                release(m, Duration.ZERO);
                continue;
            }
            // Earlier messages of this batch were slow: tell the server that the rest is still being worked on.
            if (System.nanoTime() - extendedAt > settings.ingestAckWait().toNanos() / 3) {
                received.subList(i, received.size()).forEach(waiting -> settle(waiting, Message::inProgress));
                extendedAt = System.nanoTime();
            }
            long deliveries = m.metaData().deliveredCount();
            try {
                ingestConsumer.consume(NatsCodec.decode(m.getData(), m.getHeaders()), deliveries > 1);
            } catch (RuntimeException e) {
                // Back on the queue: at once when stopping, else after a growing pause.
                release(m, running ? Duration.ofSeconds(Math.min(60, 5 * deliveries)) : Duration.ZERO);
                continue;
            }
            settle(m, Message::ack);
        }
    }

    // ---- delivery -------------------------------------------------------------------------------

    void pollDelivery() {
        List<Message> batch = gather(topology.delivery());
        if (batch.isEmpty()) {
            return;
        }
        if (!running) {
            batch.forEach(m -> release(m, Duration.ZERO));
            return;
        }
        List<BrokerMessage> messages = batch.stream().map(m -> NatsCodec.decode(m.getData(), m.getHeaders())).toList();
        try {
            deliveryWorker.process(messages);
        } catch (RuntimeException e) {
            logger.error("Could not settle a delivery batch of {} message(s); requeueing it: {}",
                    batch.size(), e.getMessage(), e);
            batch.forEach(m -> release(m, Duration.ZERO));
            return;
        }
        batch.forEach(m -> settle(m, Message::ack));
    }

    /** Up to batch-size messages: wait for the first, then take what arrives within the receive timeout. */
    private List<Message> gather(NatsTopology.Durable durable) {
        int batchSize = Math.max(1, delivery.batchSize());
        List<Message> batch = new ArrayList<>(receive(durable, batchSize));
        if (batch.isEmpty()) {
            return batch;
        }
        long started = System.currentTimeMillis();
        long window = delivery.batchWindow().toMillis();
        while (running && batch.size() < batchSize && delivery.receiveTimeout().isPositive()
                && (window <= 0 || System.currentTimeMillis() - started < window)) {
            List<Message> more = receive(durable, batchSize - batch.size(), delivery.receiveTimeout());
            if (more.isEmpty()) {
                break;
            }
            batch.addAll(more);
        }
        return batch;
    }

    // ---- delay ----------------------------------------------------------------------------------

    /** Moves the due messages of one retry tier to the delivery subject; the others stay parked until they are. */
    void pollDelay(NatsTopology.Durable tier) {
        List<Message> due = new ArrayList<>();
        long now = broker.now();
        for (Message m : receive(tier, DELAY_BATCH)) {
            long early = NatsCodec.notBefore(m.getHeaders()) - now;
            if (early > 0 || !running) {
                release(m, Duration.ofMillis(Math.max(0, early)));
            } else {
                due.add(m);
            }
        }
        if (due.isEmpty()) {
            return;
        }
        List<String> results = broker.publishEach(due.stream().map(m -> new MessageBroker.Outgoing(
                Destination.delivery(), NatsCodec.decode(m.getData(), m.getHeaders()))).toList());
        for (int i = 0; i < due.size(); i++) {
            if (results.get(i) == null) {
                settle(due.get(i), Message::ack);
            } else {
                logger.warn("Could not move a due delivery to the delivery stream: {}", results.get(i));
                release(due.get(i), DELAY_RETRY);
            }
        }
    }

    // ---- JetStream ------------------------------------------------------------------------------

    private List<Message> receive(NatsTopology.Durable durable, int max) {
        return receive(durable, max, settings.waitTime());
    }

    /**
     * What is there now, up to {@code max}; if nothing is, waits up to {@code wait} for the first message. A single
     * pull for {@code max} would wait for all of them, which delays every message of a quiet queue.
     */
    private List<Message> receive(NatsTopology.Durable durable, int max, Duration wait) {
        List<Message> received = fetch(durable, FetchConsumeOptions.builder().maxMessages(1)
                .noWaitExpiresIn(Math.max(1_000, wait.toMillis())).build());
        if (received.isEmpty() || max == 1) {
            return received;
        }
        long pending = received.get(0).metaData().pendingCount();
        if (pending > 0) {
            received.addAll(fetch(durable, FetchConsumeOptions.builder()
                    .maxMessages((int) Math.min(max - 1L, pending)).noWait().build()));
        }
        return received;
    }

    private List<Message> fetch(NatsTopology.Durable durable, FetchConsumeOptions options) {
        List<Message> received = new ArrayList<>();
        try (FetchConsumer fetch = topology.consumer(durable).fetch(options)) {
            Message m;
            while ((m = fetch.nextMessage()) != null) {
                received.add(m);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | JetStreamApiException | JetStreamStatusCheckedException e) {
            received.forEach(m -> release(m, Duration.ZERO));
            throw new IllegalStateException(e.getMessage(), e);
        } catch (RuntimeException e) {
            received.forEach(m -> release(m, Duration.ZERO));
            throw e;
        } catch (Exception e) {
            logger.debug("Closing a fetch failed: {}", e.getMessage()); // received messages are fine
        }
        return received;
    }

    private static void release(Message m, Duration delay) {
        settle(m, delay.isPositive() ? x -> x.nakWithDelay(delay) : Message::nak);
    }

    /** Best effort: without the ack the message comes back after its ack wait, and handling it is idempotent. */
    private static void settle(Message m, java.util.function.Consumer<Message> ack) {
        try {
            ack.accept(m);
        } catch (RuntimeException e) {
            logger.warn("Could not acknowledge a message of {}; it will be redelivered: {}", m.getSubject(), e.getMessage());
        }
    }

    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
