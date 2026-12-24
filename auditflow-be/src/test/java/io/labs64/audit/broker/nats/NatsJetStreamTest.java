package io.labs64.audit.broker.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.labs64.audit.broker.BrokerMessage;
import io.labs64.audit.broker.Destination;
import io.labs64.audit.broker.IngestConsumer;
import io.labs64.audit.broker.MessageBroker.Outgoing;
import io.labs64.audit.broker.MessageBroker.ScanAction;
import io.labs64.audit.delivery.BrokerPublishException;
import io.labs64.audit.delivery.DeliveryHeaders;
import io.labs64.audit.delivery.DeliveryWorker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.JetStreamManagement;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;

/** The adapter's contract against a real JetStream server; every test has streams of its own. */
@Testcontainers(disabledWithoutDocker = true)
class NatsJetStreamTest {

    @Container
    private static final NatsServer SERVER = new NatsServer();
    private static int run;

    private final IngestConsumer ingest = mock(IngestConsumer.class);
    private final DeliveryWorker worker = mock(DeliveryWorker.class);
    private final Map<String, String> settings = new HashMap<>();
    private final List<AutoCloseable> open = new ArrayList<>();
    private String prefix;

    /** One pod. */
    private record Pod(NatsConnector connector, NatsTopology topology, NatsMessageBroker broker, NatsConsumers consumers) {
        JetStreamManagement jsm() throws Exception {
            return connector.connection().jetStreamManagement();
        }

        long stored(Destination.Kind kind) {
            return NatsTopology.call(() -> connector.connection().jetStreamManagement()
                    .getStreamInfo(topology.stream(kind)).getStreamState().getMsgCount());
        }
    }

    @BeforeEach
    void ownStreams() {
        prefix = "t" + ++run;
        settings.put("streams.name-prefix", prefix + "-");
        settings.put("streams.subject-prefix", prefix + ".");
    }

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable c : open) {
            c.close();
        }
    }

    private Pod pod() {
        return pod(1, 50);
    }

    private Pod pod(int concurrency, int batchSize) {
        NatsBrokerProperties properties = NatsServer.properties(SERVER.url(), settings);
        NatsConnector connector = NatsServer.connect(properties);
        open.add(connector);
        NatsTopology topology = new NatsTopology(connector, properties);
        NatsMessageBroker broker = new NatsMessageBroker(connector, topology, Duration.ofSeconds(5));
        NatsConsumers consumers = new NatsConsumers(broker, topology, properties.consumers(), ingest, worker, concurrency,
                new NatsConsumers.DeliverySettings(true, concurrency, batchSize, Duration.ZERO, Duration.ZERO));
        consumers.running = true;
        return new Pod(connector, topology, broker, consumers);
    }

    private static BrokerMessage delivery(String event, String pipeline) {
        return DeliveryHeaders.newDelivery("{\"eventId\":\"" + event + "\"}", "acme", pipeline, event, 1_700_000_000_000L);
    }

    // ---- publish and consume --------------------------------------------------------------------

    @Test
    void anIngestedEventIsStoredHandledAndRemovedUnchanged() {
        Pod pod = pod();
        BrokerMessage sent = new BrokerMessage("{\"actor\":\"Zoë\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                Map.of("text", "line1\nü ✓", "number", 1_700_000_000_000L), "id-1");
        pod.broker().publish(Destination.ingest(), sent);
        assertThat(pod.stored(Destination.Kind.INGEST)).isEqualTo(1);

        pod.consumers().pollIngest();

        ArgumentCaptor<BrokerMessage> got = ArgumentCaptor.forClass(BrokerMessage.class);
        verify(ingest).consume(got.capture(), eq(false));
        assertThat(got.getValue().bodyAsString()).isEqualTo(sent.bodyAsString());
        assertThat(got.getValue().headers()).isEqualTo(sent.headers());
        assertThat(got.getValue().messageId()).isEqualTo("id-1");
        NatsServer.await(() -> pod.stored(Destination.Kind.INGEST) == 0);
    }

    @Test
    void aFailedIngestMessageComesBackLaterAsRedelivered() {
        Pod pod = pod();
        pod.broker().publish(Destination.ingest(), BrokerMessage.of("{}"));
        doThrow(new BrokerPublishException("dlq down")).doNothing().when(ingest).consume(any(), anyBoolean());

        pod.consumers().pollIngest();
        pod.consumers().pollIngest();                       // 1 s wait: still in its 5 s pause
        verify(ingest, times(1)).consume(any(), anyBoolean());

        long until = System.currentTimeMillis() + 10_000;
        while (pod.stored(Destination.Kind.INGEST) > 0 && System.currentTimeMillis() < until) {
            pod.consumers().pollIngest();
        }
        verify(ingest).consume(any(), eq(true));
        assertThat(pod.stored(Destination.Kind.INGEST)).isZero();
    }

    @Test
    void anUnackedMessageIsHandedOutAgainAfterItsAckWait() throws Exception {
        settings.put("consumers.ingest-ack-wait", "PT1S");
        Pod dying = pod();
        dying.broker().publish(Destination.ingest(), BrokerMessage.of("{}"));
        assertThat(dying.topology().consumer(dying.topology().ingest()).next(1_000)).isNotNull(); // and never acked
        dying.connector().close();

        Pod other = pod();
        NatsServer.await(() -> {
            other.consumers().pollIngest();
            return other.stored(Destination.Kind.INGEST) == 0;
        });
        verify(ingest).consume(any(), eq(true));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSettledDeliveryBatchIsRemovedAndAnUnsettledOneComesBackAtOnce() {
        Pod pod = pod();
        // Same message id twice (as a retry or a replay has): JetStream must not take it for a duplicate.
        pod.broker().publishAll(List.of(new Outgoing(Destination.delivery(), delivery("e1", "archive")),
                new Outgoing(Destination.delivery(), delivery("e1", "siem")),
                new Outgoing(Destination.delivery(), delivery("e1", "siem"))));
        doThrow(new BrokerPublishException("no confirm")).doNothing().when(worker).process(any());

        pod.consumers().pollDelivery();
        assertThat(pod.stored(Destination.Kind.DELIVERY)).isEqualTo(3);
        long started = System.nanoTime();
        pod.consumers().pollDelivery();

        ArgumentCaptor<List<BrokerMessage>> batch = ArgumentCaptor.forClass(List.class);
        verify(worker, times(2)).process(batch.capture());
        assertThat(batch.getAllValues().get(0)).extracting(m -> m.header(DeliveryHeaders.PIPELINE))
                .containsExactly("archive", "siem", "siem");
        assertThat(batch.getAllValues().get(1)).isNotEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("a batch closes without waiting to be full")
                .isLessThan(Duration.ofMillis(900));
    }

    @Test
    void messagesReceivedWhileStoppingAreReleasedNotWorkedOn() {
        Pod pod = pod();
        pod.broker().publish(Destination.ingest(), BrokerMessage.of("{}"));
        pod.consumers().running = false;
        pod.consumers().pollIngest();
        verify(ingest, never()).consume(any(), anyBoolean());

        pod.consumers().running = true;
        pod.consumers().pollIngest();
        verify(ingest).consume(any(), anyBoolean());
    }

    @Test
    void twoPodsShareTheWorkAndAStopLosesNothing() {
        List<String> handled = Collections.synchronizedList(new ArrayList<>());
        doAnswer(call -> handled.add(((BrokerMessage) call.getArgument(0)).bodyAsString())).when(ingest).consume(any(), anyBoolean());
        Pod first = pod(4, 50);
        Pod second = pod(4, 50);
        for (Pod p : List.of(first, second)) {
            p.consumers().running = false;
            p.consumers().start();
        }
        List<String> bodies = IntStream.range(0, 500).mapToObj(i -> "{\"n\":" + i + "}").toList();

        first.broker().publishAll(bodies.subList(0, 300).stream()
                .map(b -> new Outgoing(Destination.ingest(), BrokerMessage.of(b))).toList());
        second.consumers().stop();
        first.broker().publishAll(bodies.subList(300, 500).stream()
                .map(b -> new Outgoing(Destination.ingest(), BrokerMessage.of(b))).toList());

        NatsServer.await(() -> first.stored(Destination.Kind.INGEST) == 0);
        first.consumers().stop();
        assertThat(handled).containsExactlyInAnyOrderElementsOf(bodies);
    }

    // ---- delays ---------------------------------------------------------------------------------

    @Test
    void aDelayedDeliveryReturnsToTheDeliveryStreamWhenDueAndNotBefore() {
        Pod pod = pod();
        NatsTopology.Durable tier = pod.topology().delays().get(0);
        long sent = System.currentTimeMillis();
        pod.broker().publish(Destination.delay(Duration.ofSeconds(5)), delivery("e1", "archive"));

        pod.consumers().pollDelay(tier);
        assertThat(pod.stored(Destination.Kind.DELIVERY)).isZero();

        NatsServer.await(() -> {
            pod.consumers().pollDelay(tier);
            return pod.stored(Destination.Kind.DELIVERY) == 1;
        });
        assertThat(System.currentTimeMillis() - sent).isBetween(5_000L, 8_000L);
        NatsServer.await(() -> pod.stored(Destination.Kind.DELAY) == 0);
        pod.consumers().pollDelivery();
        verify(worker).process(any());
    }

    @Test
    void parkedRetriesDoNotHoldUpFreshDeliveries() {
        settings.put("consumers.max-ack-pending", "5");
        Pod pod = pod();
        pod.broker().publishAll(IntStream.range(0, 200)
                .mapToObj(i -> new Outgoing(Destination.delay(Duration.ofHours(1)), delivery("p" + i, "down"))).toList());
        NatsTopology.Durable hour = pod.topology().delays().stream().filter(d -> d.name().endsWith("-3600s")).findFirst().orElseThrow();
        pod.consumers().pollDelay(hour);
        pod.consumers().pollDelay(hour);

        pod.broker().publish(Destination.delivery(), delivery("fresh", "archive"));
        pod.consumers().pollDelivery();

        verify(worker).process(any());
        assertThat(pod.stored(Destination.Kind.DELAY)).isEqualTo(200);
    }

    // ---- DLQ ------------------------------------------------------------------------------------

    @Test
    void aScanSeesOneTenantOnlyAndRemovesOnlyWhatWasAcked() {
        Pod pod = pod();
        pod.broker().ensureTenantDlq("a.b");
        for (String tenant : List.of("a.b", "a", "a_b", "a.b", "a.b")) {
            pod.broker().publish(Destination.tenantDlq(tenant), BrokerMessage.of(tenant + pod.stored(Destination.Kind.TENANT_DLQ)));
        }

        List<String> seen = new ArrayList<>();
        long counted = pod.broker().scan(Destination.tenantDlq("a.b"), m -> {
            seen.add(m.bodyAsString());
            // As a replay that fails again at once: the new entry must not extend this scan.
            pod.broker().publish(Destination.tenantDlq("a.b"), BrokerMessage.of("again"));
            return seen.size() == 1 ? ScanAction.ACK_COUNTED : seen.size() == 2 ? ScanAction.KEEP_COUNTED : ScanAction.KEEP;
        });

        assertThat(seen).containsExactly("a.b0", "a.b3", "a.b4");
        assertThat(counted).isEqualTo(2);
        assertThat(contents(pod, Destination.tenantDlq("a.b"))).containsExactly("a.b3", "a.b4", "again", "again", "again");
        assertThat(contents(pod, Destination.tenantDlq("a"))).containsExactly("a1");
        assertThat(contents(pod, Destination.tenantDlq("nobody"))).isEmpty();
        assertThat(contents(pod, Destination.ingestDlq())).isEmpty();
    }

    @Test
    void aFailingVisitorKeepsTheEntry() {
        Pod pod = pod();
        pod.broker().publish(Destination.ingestDlq(), BrokerMessage.of("x"));

        assertThatThrownBy(() -> pod.broker().scan(Destination.ingestDlq(), m -> {
            throw new BrokerPublishException("replay failed");
        })).isInstanceOf(BrokerPublishException.class);

        assertThat(contents(pod, Destination.ingestDlq())).containsExactly("x");
        assertThatThrownBy(() -> pod.broker().scan(Destination.delivery(), m -> ScanAction.KEEP))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static List<String> contents(Pod pod, Destination queue) {
        List<String> bodies = new ArrayList<>();
        pod.broker().scan(queue, m -> {
            bodies.add(m.bodyAsString());
            return ScanAction.KEEP;
        });
        return bodies;
    }

    // ---- retention and replay -------------------------------------------------------------------

    @Test
    void withLimitsRetentionHandledEventsCanBeReplayedFromAPointInTime() throws Exception {
        settings.put("streams.ingest-retention", "limits");
        Pod pod = pod();
        pod.broker().publish(Destination.ingest(), BrokerMessage.of("old"));
        Thread.sleep(50);
        Instant from = Instant.now();
        Thread.sleep(50);
        pod.broker().publish(Destination.ingest(), BrokerMessage.of("new"));
        pod.consumers().pollIngest();
        verify(ingest, times(2)).consume(any(), anyBoolean());
        assertThat(pod.stored(Destination.Kind.INGEST)).isEqualTo(2);
        assertThat(pod.jsm().getStreamInfo(prefix + "-ingest").getConfiguration().getMaxAge()).isEqualTo(Duration.ofDays(7));

        settings.put("consumers.ingest-durable", "replay-1");
        settings.put("consumers.ingest-start-time", from.toString());
        doNothing().when(ingest).consume(any(), anyBoolean());
        pod().consumers().pollIngest();

        ArgumentCaptor<BrokerMessage> got = ArgumentCaptor.forClass(BrokerMessage.class);
        verify(ingest, times(3)).consume(got.capture(), anyBoolean());
        assertThat(got.getAllValues().get(2).bodyAsString()).isEqualTo("new");
    }

    // ---- failures -------------------------------------------------------------------------------

    @Test
    void aFullStreamRefusesNewEventsAndKeepsTheOldOnes() {
        settings.put("streams.max-bytes", "2000");
        Pod pod = pod();
        BrokerMessage big = BrokerMessage.of("x".repeat(900));

        List<String> results = pod.broker().publishEach(IntStream.range(0, 4).mapToObj(i -> new Outgoing(Destination.ingest(), big)).toList());

        assertThat(results.get(0)).isNull();
        assertThat(results.get(3)).contains("maximum bytes exceeded");
        assertThat(pod.stored(Destination.Kind.INGEST)).isEqualTo(results.stream().filter(r -> r == null).count());
    }

    @Test
    void aTooLargeMessageFailsAloneAndTheServerLimitIsReported() {
        Pod pod = pod();
        assertThat(pod.broker().maxMessageBytes()).isEqualTo(1024 * 1024);

        List<String> results = pod.broker().publishEach(List.of(
                new Outgoing(Destination.ingest(), BrokerMessage.of("x".repeat(1024 * 1024 + 1))),
                new Outgoing(Destination.ingest(), BrokerMessage.of("{}"))));

        assertThat(results.get(0)).startsWith("message too large");
        assertThat(results.get(1)).isNull();
    }

    @Test
    void missingStreamsAreAnErrorWhenTheyMustExist() {
        settings.put("streams.create", "false");
        Pod pod = pod();

        assertThat(pod.broker().publishEach(List.of(new Outgoing(Destination.ingest(), BrokerMessage.of("{}")))))
                .singleElement().asString().contains("does not exist");
    }

    @Test
    void anExistingStreamIsUsedAsItIsAndASubjectOfAnotherStreamIsAFailure() throws Exception {
        Pod pod = pod();
        pod.jsm().addStream(StreamConfiguration.builder().name(prefix + "-ingest").subjects(prefix + ".ingest")
                .storageType(StorageType.Memory).maxMessages(7).build());
        pod.jsm().addStream(StreamConfiguration.builder().name(prefix + "-delivery").subjects(prefix + ".elsewhere")
                .storageType(StorageType.Memory).build());
        pod.jsm().addStream(StreamConfiguration.builder().name(prefix + "-other").subjects(prefix + ".delivery")
                .storageType(StorageType.Memory).build());

        pod.broker().publish(Destination.ingest(), BrokerMessage.of("{}"));

        assertThat(pod.jsm().getStreamInfo(prefix + "-ingest").getConfiguration().getMaxMsgs()).isEqualTo(7);
        assertThatThrownBy(() -> pod.broker().publish(Destination.delivery(), BrokerMessage.of("{}")))
                .isInstanceOf(BrokerPublishException.class);
    }

    @Test
    void aDeletedStreamIsCreatedAgain() throws Exception {
        Pod pod = pod();
        pod.broker().publish(Destination.ingest(), BrokerMessage.of("{}"));
        pod.jsm().deleteStream(prefix + "-ingest");

        assertThatThrownBy(() -> pod.broker().publish(Destination.ingest(), BrokerMessage.of("{}")))
                .isInstanceOf(BrokerPublishException.class);
        pod.broker().publish(Destination.ingest(), BrokerMessage.of("{}"));
        assertThat(pod.stored(Destination.Kind.INGEST)).isEqualTo(1);
    }

    @Test
    void aChangedAckWaitReachesTheExistingConsumer() throws Exception {
        pod().consumers().pollIngest();
        settings.put("consumers.ingest-ack-wait", "PT42S");
        Pod changed = pod();
        changed.consumers().pollIngest();

        assertThat(changed.jsm().getConsumerInfo(prefix + "-ingest", "auditflow-ingest").getConsumerConfiguration().getAckWait())
                .isEqualTo(Duration.ofSeconds(42));
    }

    // ---- operations -----------------------------------------------------------------------------

    @Test
    void healthAndMetricsShowTheBacklog() {
        Pod pod = pod();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        NatsMonitor monitor = new NatsMonitor(pod.connector(), pod.topology(), registry, Duration.ofHours(1));
        open.add(0, monitor);
        pod.broker().publish(Destination.delivery(), delivery("e1", "archive"));
        pod.broker().publish(Destination.delivery(), delivery("e2", "archive"));
        pod.broker().publish(Destination.tenantDlq("acme"), BrokerMessage.of("{}"));
        assertThat(registry.get("auditflow.nats.consumer.pending").tag("stage", "delivery").gauge().value()).isNaN();

        monitor.refresh();

        assertThat(monitor.health().getStatus().getCode()).isEqualTo("UP");
        assertThat(monitor.health().getDetails()).containsEntry("pending", 2L);
        assertThat(registry.get("auditflow.nats.connected").gauge().value()).isEqualTo(1);
        assertThat(registry.get("auditflow.nats.consumer.pending").tag("stage", "delivery").gauge().value()).isEqualTo(2);
        assertThat(registry.get("auditflow.nats.consumer.pending").tag("stage", "delay").gauge().value()).isZero();
        assertThat(registry.get("auditflow.nats.stream.messages").tag("stream", "dlq").gauge().value()).isEqualTo(1);
    }
}
