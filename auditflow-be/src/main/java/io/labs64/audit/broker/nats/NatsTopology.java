package io.labs64.audit.broker.nats;

import java.io.IOException;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.labs64.audit.broker.Destination;
import io.labs64.audit.delivery.RetryPolicy;
import io.nats.client.Connection;
import io.nats.client.ConsumerContext;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.api.AckPolicy;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.ConsumerInfo;
import io.nats.client.api.DeliverPolicy;
import io.nats.client.api.DiscardPolicy;
import io.nats.client.api.RetentionPolicy;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;

/**
 * Creates and resolves the streams and durable consumers of {@link NatsNames}, on first use and cached until
 * the next (re)connect. A stream that exists is used as it is (its settings, e.g. from an operator or
 * Terraform, are never changed); of an existing consumer only the ack wait and the pending limit are updated.
 *
 * <p>Nothing is lost silently: a full stream refuses the publish ({@code discard=new}) instead of dropping its
 * oldest message, and redelivery has no limit, since the application decides when a message is dead.</p>
 */
class NatsTopology {

    private static final Logger logger = LoggerFactory.getLogger(NatsTopology.class);

    private static final int STREAM_NOT_FOUND = 10059;
    private static final int STREAM_NAME_IN_USE = 10058;
    private static final int CONSUMER_NOT_FOUND = 10014;

    static final String DELIVERY_DURABLE = "auditflow-delivery";
    static final String DELAY_DURABLE_PREFIX = "auditflow-delay-";
    /**
     * Parked messages a tier's consumer looks at; the rest wait in the stream. Enough, because a tier is FIFO with
     * one fixed delay: whatever comes later is due later.
     */
    private static final int DELAY_MAX_ACK_PENDING = 1_000;

    /** A durable consumer: its stream, the subject it reads, and how the server treats what it handed out. */
    record Durable(Destination.Kind stage, String name, String subject, Duration ackWait, int maxAckPending) {
    }

    private final NatsConnector connector;
    private final NatsBrokerProperties properties;
    private final NatsNames names;
    private final Map<Destination.Kind, Boolean> streams = new ConcurrentHashMap<>();
    private final Map<String, ConsumerContext> consumers = new ConcurrentHashMap<>();

    /** One thread looks something up (and creates it), the others wait for it instead of doing the same. */
    private final ReentrantLock lookup = new ReentrantLock();

    NatsTopology(NatsConnector connector, NatsBrokerProperties properties) {
        this.connector = connector;
        this.properties = properties;
        this.names = new NatsNames(properties.streams().namePrefix(), properties.streams().subjectPrefix());
        connector.onConnected(this::forget);
    }

    NatsNames names() {
        return names;
    }

    Durable ingest() {
        return new Durable(Destination.Kind.INGEST, properties.consumers().ingestDurable(),
                names.subject(Destination.ingest()), properties.consumers().ingestAckWait(),
                properties.consumers().maxAckPending());
    }

    Durable delivery() {
        return new Durable(Destination.Kind.DELIVERY, DELIVERY_DURABLE, names.subject(Destination.delivery()),
                properties.consumers().deliveryAckWait(), properties.consumers().maxAckPending());
    }

    List<Durable> delays() {
        List<Durable> delays = new ArrayList<>();
        for (Duration tier : RetryPolicy.TIERS) {
            delays.add(new Durable(Destination.Kind.DELAY, DELAY_DURABLE_PREFIX + tier.toSeconds() + "s",
                    names.delaySubject(tier), properties.consumers().ingestAckWait(), DELAY_MAX_ACK_PENDING));
        }
        return delays;
    }

    /** Look everything up again on the next use (reconnected, or something turned out to be gone). */
    void forget() {
        streams.clear();
        consumers.clear();
    }

    /** The stream's name, after making sure it exists. */
    String stream(Destination.Kind kind) {
        String name = names.stream(kind);
        if (!streams.containsKey(kind)) {
            lookup.lock();
            try {
                if (!streams.containsKey(kind)) {
                    call(() -> ensureStream(connector.connection().jetStreamManagement(), kind, name));
                    streams.put(kind, true);
                }
            } finally {
                lookup.unlock();
            }
        }
        return name;
    }

    ConsumerContext consumer(Durable durable) {
        ConsumerContext cached = consumers.get(durable.name());
        if (cached != null) {
            return cached;
        }
        lookup.lock();
        try {
            cached = consumers.get(durable.name());
            if (cached != null) {
                return cached;
            }
            String stream = stream(durable.stage());
            ConsumerContext context = call(() -> {
                Connection connection = connector.connection();
                ensureConsumer(connection.jetStreamManagement(), stream, durable);
                return connection.getConsumerContext(stream, durable.name());
            });
            consumers.put(durable.name(), context);
            return context;
        } finally {
            lookup.unlock();
        }
    }

    private String ensureStream(JetStreamManagement jsm, Destination.Kind kind, String name)
            throws IOException, JetStreamApiException {
        try {
            return jsm.getStreamInfo(name).getConfiguration().getName();
        } catch (JetStreamApiException e) {
            if (e.getApiErrorCode() != STREAM_NOT_FOUND) {
                throw e;
            }
        }
        if (!properties.streams().create()) {
            throw new IllegalStateException("JetStream stream '" + name + "' does not exist and "
                    + "auditflow.broker.nats.streams.create is false");
        }
        logger.info("Creating JetStream stream '{}'", name);
        try {
            jsm.addStream(streamConfiguration(kind));
        } catch (JetStreamApiException e) {
            if (e.getApiErrorCode() != STREAM_NAME_IN_USE) { // another pod, with other settings, was faster
                throw e;
            }
        }
        return name;
    }

    StreamConfiguration streamConfiguration(Destination.Kind kind) {
        NatsBrokerProperties.Streams s = properties.streams();
        RetentionPolicy retention = RetentionPolicy.Limits;
        Duration maxAge = Duration.ZERO; // unlimited
        switch (kind) {
            case INGEST -> {
                if (s.ingestRetention() == NatsBrokerProperties.Retention.LIMITS) {
                    maxAge = s.ingestMaxAge();
                } else {
                    retention = RetentionPolicy.WorkQueue;
                }
            }
            case DELIVERY, DELAY -> retention = RetentionPolicy.WorkQueue;
            case INGEST_DLQ, TENANT_DLQ, QUARANTINE -> maxAge = s.dlqMaxAge();
        }
        return StreamConfiguration.builder()
                .name(names.stream(kind))
                .description("Labs64.IO AuditFlow")
                .subjects(names.streamSubject(kind))
                .retentionPolicy(retention)
                .discardPolicy(DiscardPolicy.New)
                .storageType(s.storage() == NatsBrokerProperties.Storage.MEMORY ? StorageType.Memory : StorageType.File)
                .replicas(s.replicas())
                .maxBytes(s.maxBytes() > 0 ? s.maxBytes() : -1)
                .maxAge(maxAge)
                .build();
    }

    private void ensureConsumer(JetStreamManagement jsm, String stream, Durable durable)
            throws IOException, JetStreamApiException {
        ConsumerInfo existing = null;
        try {
            existing = jsm.getConsumerInfo(stream, durable.name());
        } catch (JetStreamApiException e) {
            if (e.getApiErrorCode() != CONSUMER_NOT_FOUND) {
                throw e;
            }
        }
        if (existing != null) {
            ConsumerConfiguration current = existing.getConsumerConfiguration();
            boolean same = durable.ackWait().equals(current.getAckWait())
                    && durable.maxAckPending() == current.getMaxAckPending();
            if (!same && properties.streams().create()) {
                logger.info("Updating JetStream consumer '{}' of '{}'", durable.name(), stream);
                jsm.addOrUpdateConsumer(stream, ConsumerConfiguration.builder(current)
                        .ackWait(durable.ackWait()).maxAckPending(durable.maxAckPending()).build());
            }
            return;
        }
        if (!properties.streams().create()) {
            throw new IllegalStateException("JetStream consumer '" + durable.name() + "' of stream '" + stream
                    + "' does not exist and auditflow.broker.nats.streams.create is false");
        }
        ConsumerConfiguration.Builder config = ConsumerConfiguration.builder()
                .durable(durable.name())
                .filterSubject(durable.subject())
                .ackPolicy(AckPolicy.Explicit)
                .ackWait(durable.ackWait())
                .maxAckPending(durable.maxAckPending())
                .maxDeliver(-1)
                .deliverPolicy(DeliverPolicy.All);
        if (durable.stage() == Destination.Kind.INGEST && properties.consumers().ingestStartTime() != null) {
            config.deliverPolicy(DeliverPolicy.ByStartTime)
                    .startTime(properties.consumers().ingestStartTime().atZone(ZoneOffset.UTC));
        }
        logger.info("Creating JetStream consumer '{}' of '{}'", durable.name(), stream);
        jsm.addOrUpdateConsumer(stream, config.build()); // idempotent when another pod creates the same one
    }

    @FunctionalInterface
    interface Call<T> {
        T run() throws IOException, JetStreamApiException;
    }

    static <T> T call(Call<T> call) {
        try {
            return call.run();
        } catch (IOException | JetStreamApiException e) {
            throw new IllegalStateException("JetStream: " + e.getMessage(), e);
        }
    }
}
