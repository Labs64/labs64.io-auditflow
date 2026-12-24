package io.labs64.audit.broker.nats;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.labs64.audit.broker.Destination;
import io.labs64.audit.broker.MessageBroker;
import io.labs64.audit.delivery.RetryPolicy;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.JetStreamOptions;
import io.nats.client.Message;
import io.nats.client.PublishOptions;
import io.nats.client.api.MessageInfo;
import io.nats.client.api.PublishAck;

/**
 * NATS JetStream adapter ({@code auditflow.broker.type=nats}). The publish ack is the confirm: the stream
 * leader sends it once the message is stored (on a majority of the replicas of a replicated stream).
 *
 * <p>Differences to RabbitMQ the application relies on being handled here:</p>
 * <ul>
 *   <li><b>Delays</b>: a delayed delivery is stored on its retry tier's subject with a
 *       {@link NatsCodec#NOT_BEFORE} header; {@link NatsConsumers} moves it to the delivery subject when due.
 *       Every tier has its own consumer, so parked messages never use up the delivery consumer's pending
 *       limit;</li>
 *   <li><b>Size</b>: the server's {@code max_payload}, 1 MiB by default ({@link #maxMessageBytes()});</li>
 *   <li><b>DLQ scans</b> read the stream by sequence, without a consumer.</li>
 * </ul>
 */
public class NatsMessageBroker implements MessageBroker {

    private static final Logger logger = LoggerFactory.getLogger(NatsMessageBroker.class);

    public static final String TYPE = "nats";

    private static final int DEFAULT_MAX_PAYLOAD = 1024 * 1024;
    private static final int NO_MESSAGE_FOUND = 10037;

    private final NatsConnector connector;
    private final NatsTopology topology;
    private final Duration publishTimeout;
    private final LongSupplier clock;
    private volatile int maxPayload = DEFAULT_MAX_PAYLOAD;

    NatsMessageBroker(NatsConnector connector, NatsTopology topology, Duration publishTimeout) {
        this(connector, topology, publishTimeout, System::currentTimeMillis);
    }

    NatsMessageBroker(NatsConnector connector, NatsTopology topology, Duration publishTimeout, LongSupplier clock) {
        this.connector = connector;
        this.topology = topology;
        this.publishTimeout = publishTimeout;
        this.clock = clock;
    }

    /** Epoch millis; the clock not-before times are measured with. */
    long now() {
        return clock.getAsLong();
    }

    @Override
    public String type() {
        return TYPE;
    }

    /** What the connected server accepts; the last known value while disconnected. */
    @Override
    public int maxMessageBytes() {
        if (connector.isConnected()) {
            long reported = connector.connection().getMaxPayload();
            if (reported > 0) {
                maxPayload = (int) Math.min(Integer.MAX_VALUE, reported);
            }
        }
        return maxPayload;
    }

    @Override
    public List<String> publishEach(List<Outgoing> messages) {
        String[] results = new String[messages.size()];
        Arrays.fill(results, "not sent");
        JetStream jetStream;
        try {
            jetStream = connector.connection().jetStream(JetStreamOptions.builder().requestTimeout(publishTimeout).build());
        } catch (IOException | RuntimeException e) {
            Arrays.fill(results, "publish failed: " + e.getMessage());
            return Arrays.asList(results);
        }
        int limit = maxMessageBytes();
        List<CompletableFuture<PublishAck>> acks = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            acks.add(null);
            Destination destination = messages.get(i).destination();
            try {
                long notBefore = destination.kind() == Destination.Kind.DELAY
                        ? now() + RetryPolicy.tierFor(destination.delay()).toMillis() : 0;
                Message encoded = NatsCodec.encode(topology.names().subject(destination), messages.get(i).message(), notBefore);
                int size = NatsCodec.size(encoded);
                if (size > limit) {
                    results[i] = "message too large: " + size + " bytes, NATS accepts " + limit;
                    continue;
                }
                // The expected stream turns a subject that some other stream captured into a failure, not a loss.
                acks.set(i, jetStream.publishAsync(encoded, PublishOptions.builder()
                        .expectedStream(topology.stream(destination.kind())).build()));
            } catch (RuntimeException e) {
                results[i] = "publish failed: " + e.getMessage();
            }
        }
        await(acks, results);
        return Arrays.asList(results);
    }

    private void await(List<CompletableFuture<PublishAck>> acks, String[] results) {
        long deadline = System.nanoTime() + publishTimeout.toNanos();
        for (int i = 0; i < acks.size(); i++) {
            if (acks.get(i) == null) {
                continue;
            }
            try {
                acks.get(i).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                results[i] = null;
            } catch (TimeoutException e) {
                results[i] = "no publish ack within " + publishTimeout;
            } catch (ExecutionException e) {
                results[i] = "not stored by JetStream: " + e.getCause().getMessage();
                topology.forget(); // the stream may be gone: look again, and create it, on the next publish
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                results[i] = "interrupted while waiting for the publish ack";
            }
        }
    }

    /** The DLQ stream holds all tenants, one subject each; there is nothing to create per tenant. */
    @Override
    public void ensureTenantDlq(String tenantId) {
        topology.stream(Destination.Kind.TENANT_DLQ);
    }

    /**
     * Reads the queue's subject by sequence up to the last message at the start, so entries added meanwhile (a
     * replay that fails again) do not extend the scan. Kept messages are not touched at all.
     */
    @Override
    public long scan(Destination queue, ScanVisitor visitor) {
        if (queue.kind() != Destination.Kind.TENANT_DLQ && queue.kind() != Destination.Kind.INGEST_DLQ) {
            throw new IllegalArgumentException("Not a scannable queue: " + queue.kind());
        }
        String stream = topology.stream(queue.kind());
        String subject = topology.names().subject(queue);
        return NatsTopology.call(() -> {
            JetStreamManagement jsm = connector.connection().jetStreamManagement();
            long last = jsm.getStreamInfo(stream).getStreamState().getLastSequence();
            long counted = 0;
            long next = 1;
            while (next <= last) {
                MessageInfo entry = nextEntry(jsm, stream, next, subject);
                if (entry == null || entry.getSeq() > last) {
                    break;
                }
                next = entry.getSeq() + 1;
                ScanAction action = visit(visitor, entry);
                if (action == ScanAction.ACK_COUNTED) {
                    delete(jsm, stream, entry.getSeq());
                }
                if (action != ScanAction.KEEP) {
                    counted++;
                }
            }
            return counted;
        });
    }

    private static MessageInfo nextEntry(JetStreamManagement jsm, String stream, long from, String subject)
            throws IOException, JetStreamApiException {
        try {
            return jsm.getNextMessage(stream, from, subject);
        } catch (JetStreamApiException e) {
            if (e.getApiErrorCode() == NO_MESSAGE_FOUND) {
                return null;
            }
            throw e;
        }
    }

    private static ScanAction visit(ScanVisitor visitor, MessageInfo entry) {
        try {
            return visitor.visit(NatsCodec.decode(entry.getData(), entry.getHeaders()));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private static void delete(JetStreamManagement jsm, String stream, long sequence)
            throws IOException, JetStreamApiException {
        try {
            jsm.deleteMessage(stream, sequence, false);
        } catch (JetStreamApiException e) {
            if (e.getErrorCode() != 404 && e.getApiErrorCode() != NO_MESSAGE_FOUND) {
                // Someone else (a parallel scan) removed it first is fine; anything else is not.
                logger.warn("Could not remove entry {} of {}: {}", sequence, stream, e.getMessage());
                throw e;
            }
        }
    }
}
