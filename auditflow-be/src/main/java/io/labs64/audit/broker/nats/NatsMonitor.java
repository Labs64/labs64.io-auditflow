package io.labs64.audit.broker.nats;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.ToDoubleFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

import io.labs64.audit.broker.Destination;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.nats.client.api.ConsumerInfo;

/**
 * What an operator sees of JetStream: {@code nats} in /actuator/health, and gauges that a background thread
 * refreshes, so a scrape never waits for the server. They describe the shared streams, so every pod reports the
 * same numbers: aggregate them with {@code max}, not {@code sum}. While the server cannot be asked they are
 * {@code NaN} rather than stale.
 */
class NatsMonitor implements HealthIndicator, AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(NatsMonitor.class);

    /** Backlog of one stage: waiting, handed out and not acked (for delay: parked), and of those handed out again. */
    record Backlog(double pending, double ackPending, double redelivered) {
        static final Backlog UNKNOWN = new Backlog(Double.NaN, Double.NaN, Double.NaN);

        static Backlog of(ConsumerInfo info) {
            return new Backlog(info.getNumPending(), info.getNumAckPending(), info.getRedelivered());
        }

        Backlog plus(Backlog other) {
            return new Backlog(pending + other.pending, ackPending + other.ackPending, redelivered + other.redelivered);
        }
    }

    private static final Map<String, Destination.Kind> STORES = Map.of("dlq", Destination.Kind.TENANT_DLQ,
            "ingest-dlq", Destination.Kind.INGEST_DLQ, "quarantine", Destination.Kind.QUARANTINE);

    private final NatsConnector connector;
    private final NatsTopology topology;
    private final Map<String, Backlog> backlogs = new ConcurrentHashMap<>();
    private final Map<String, Double> stored = new ConcurrentHashMap<>();
    private final ScheduledExecutorService refresher = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("nats-monitor").daemon().factory());

    NatsMonitor(NatsConnector connector, NatsTopology topology, MeterRegistry registry, Duration interval) {
        this.connector = connector;
        this.topology = topology;
        Gauge.builder("auditflow.nats.connected", connector, c -> c.isConnected() ? 1 : 0)
                .description("1 while this pod is connected to NATS").register(registry);
        FunctionCounter.builder("auditflow.nats.reconnects", connector, NatsConnector::reconnects)
                .description("Reconnects of this pod to NATS").register(registry);
        for (String stage : List.of("ingest", "delivery", "delay")) {
            backlog(registry, "pending", "Messages not handed to a consumer yet (lag)", stage, Backlog::pending);
            backlog(registry, "ack.pending", "Messages handed out and not acknowledged yet", stage, Backlog::ackPending);
            backlog(registry, "redelivered", "Unacknowledged messages that were handed out more than once", stage,
                    Backlog::redelivered);
        }
        STORES.keySet().forEach(stream -> Gauge.builder("auditflow.nats.stream.messages", stored,
                        s -> s.getOrDefault(stream, Double.NaN))
                .description("Messages kept in a dead-letter or quarantine stream").tag("stream", stream).register(registry));
        long millis = Math.max(1_000, interval.toMillis());
        refresher.scheduleWithFixedDelay(this::refresh, millis, millis, TimeUnit.MILLISECONDS);
    }

    private void backlog(MeterRegistry registry, String name, String description, String stage,
                         ToDoubleFunction<Backlog> value) {
        Gauge.builder("auditflow.nats.consumer." + name, backlogs,
                        b -> value.applyAsDouble(b.getOrDefault(stage, Backlog.UNKNOWN)))
                .description(description).tag("stage", stage).register(registry);
    }

    void refresh() {
        try {
            backlogs.put("ingest", backlog(topology.ingest()));
            backlogs.put("delivery", backlog(topology.delivery()));
            backlogs.put("delay", topology.delays().stream().map(this::backlog).reduce(Backlog::plus).orElseThrow());
            STORES.forEach((name, kind) -> {
                String stream = topology.stream(kind);
                stored.put(name, (double) NatsTopology.call(() -> connector.connection().jetStreamManagement()
                        .getStreamInfo(stream).getStreamState().getMsgCount()));
            });
        } catch (RuntimeException e) {
            backlogs.clear();
            stored.clear();
            logger.debug("Could not read the JetStream state: {}", e.getMessage());
        }
    }

    private Backlog backlog(NatsTopology.Durable durable) {
        return Backlog.of(NatsTopology.call(() -> topology.consumer(durable).getConsumerInfo()));
    }

    /** The delivery stream is reachable, with its backlog. */
    @Override
    public Health health() {
        try {
            ConsumerInfo info = NatsTopology.call(() -> topology.consumer(topology.delivery()).getConsumerInfo());
            return Health.up()
                    .withDetail("server", NatsConnector.describe(connector.connection()))
                    .withDetail("stream", info.getStreamName())
                    .withDetail("pending", info.getNumPending())
                    .withDetail("ackPending", info.getNumAckPending())
                    .withDetail("redelivered", info.getRedelivered())
                    .build();
        } catch (RuntimeException e) {
            return Health.down().withDetail("error", String.valueOf(e.getMessage())).build();
        }
    }

    @Override
    public void close() {
        refresher.shutdownNow();
    }
}
