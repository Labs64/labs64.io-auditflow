package io.labs64.audit.broker.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Network;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.labs64.audit.broker.BrokerMessage;
import io.labs64.audit.broker.Destination;
import io.labs64.audit.broker.IngestConsumer;
import io.labs64.audit.broker.MessageBroker.Outgoing;
import io.labs64.audit.delivery.DeliveryWorker;

/** The production setup: three servers, streams with three replicas, and the stream's leader dies under load. */
@Testcontainers(disabledWithoutDocker = true)
class NatsClusterTest {

    @Test
    void everyAcknowledgedEventSurvivesTheLossOfTheStreamLeader() throws Exception {
        try (Network network = Network.newNetwork()) {
            List<NatsServer> servers = new ArrayList<>();
            try {
                for (int i = 1; i <= 3; i++) {
                    String config = """
                            server_name: n%d
                            cluster {
                              name: c, port: 6222, no_advertise: true
                              routes: [ "nats://n1:6222", "nats://n2:6222", "nats://n3:6222" ]
                            }
                            """.formatted(i);
                    servers.add(new NatsServer("--config", "/nats.conf").withNetwork(network).withNetworkAliases("n" + i)
                            .withCopyToContainer(Transferable.of(config), "/nats.conf"));
                }
                servers.parallelStream().forEach(NatsServer::start);

                NatsBrokerProperties properties = NatsServer.properties(
                        servers.stream().map(NatsServer::url).collect(Collectors.joining(",")), Map.of("streams.replicas", "3"));
                Set<String> handled = ConcurrentHashMap.newKeySet();
                IngestConsumer ingest = mock(IngestConsumer.class);
                doAnswer(c -> handled.add(((BrokerMessage) c.getArgument(0)).bodyAsString())).when(ingest).consume(any(), anyBoolean());
                try (NatsConnector connector = NatsServer.connect(properties)) {
                    NatsTopology topology = new NatsTopology(connector, properties);
                    NatsMessageBroker broker = new NatsMessageBroker(connector, topology, Duration.ofSeconds(3));
                    NatsServer.await(() -> publish(broker, "first")); // the cluster elects its leaders first
                    NatsConsumers consumers = new NatsConsumers(broker, topology, properties.consumers(), ingest,
                            mock(DeliveryWorker.class), 2,
                            new NatsConsumers.DeliverySettings(true, 1, 50, Duration.ofSeconds(1), Duration.ZERO));
                    consumers.start();

                    List<String> stored = new ArrayList<>(List.of("first"));
                    for (int i = 0; i < 600; i++) {
                        if (i == 200) {
                            String leader = NatsTopology.call(() -> connector.connection().jetStreamManagement()
                                    .getStreamInfo("labs64-audit-ingest").getClusterInfo().getLeader());
                            NatsServer dying = servers.get(leader.charAt(1) - '1');
                            dying.getDockerClient().killContainerCmd(dying.getContainerId()).exec();
                        }
                        String body = "e" + i;
                        if (publish(broker, body)) {
                            stored.add(body);
                        }
                    }
                    NatsServer.await(() -> publish(broker, "last")); // publishing works again with two servers
                    stored.add("last");

                    NatsServer.await(Duration.ofSeconds(60), () -> handled.containsAll(stored));
                    consumers.stop();
                    assertThat(stored.size()).isGreaterThan(202);
                }
            } finally {
                servers.forEach(NatsServer::stop);
            }
        }
    }

    private static boolean publish(NatsMessageBroker broker, String body) {
        return broker.publishEach(List.of(new Outgoing(Destination.ingest(), BrokerMessage.of(body)))).get(0) == null;
    }
}
