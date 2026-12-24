package io.labs64.audit.broker.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.labs64.audit.broker.BrokerMessage;
import io.labs64.audit.broker.Destination;
import io.labs64.audit.broker.IngestConsumer;
import io.labs64.audit.broker.MessageBroker.Outgoing;
import io.labs64.audit.delivery.DeliveryWorker;

/** The server goes away and comes back, under a running pod. */
@Testcontainers(disabledWithoutDocker = true)
class NatsRecoveryTest {

    @Test
    void aPodSurvivesABrokerRestartWithoutLosingEvents() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        try (NatsServer server = new NatsServer()) {
            server.setPortBindings(List.of(port + ":" + NatsServer.PORT)); // a restart would change a random port
            List<String> handled = Collections.synchronizedList(new ArrayList<>());
            IngestConsumer ingest = mock(IngestConsumer.class);
            doAnswer(c -> handled.add(((BrokerMessage) c.getArgument(0)).bodyAsString())).when(ingest).consume(any(), anyBoolean());

            NatsBrokerProperties properties = NatsServer.properties("nats://" + server.getHost() + ":" + port, Map.of());
            // Before the server exists: the connector keeps trying instead of failing the start.
            try (NatsConnector connector = new NatsConnector(NatsBrokerConfiguration.options(properties, null, true))) {
                connector.start();
                NatsTopology topology = new NatsTopology(connector, properties);
                NatsMessageBroker broker = new NatsMessageBroker(connector, topology, Duration.ofSeconds(2));
                assertThat(publish(broker, "early")).contains("not connected");

                server.start();
                NatsServer.await(connector::isConnected);
                assertThat(publish(broker, "before")).isNull(); // stored, not consumed yet

                server.getDockerClient().stopContainerCmd(server.getContainerId()).withTimeout(5).exec();
                NatsServer.await(() -> !connector.isConnected());
                long started = System.nanoTime();
                assertThat(publish(broker, "while down")).contains("not connected");
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));

                server.getDockerClient().startContainerCmd(server.getContainerId()).exec();
                NatsServer.await(connector::isConnected);
                assertThat(connector.reconnects()).isPositive();
                NatsConsumers consumers = new NatsConsumers(broker, topology, properties.consumers(), ingest,
                        mock(DeliveryWorker.class), 2,
                        new NatsConsumers.DeliverySettings(true, 1, 50, Duration.ofSeconds(1), Duration.ZERO));
                consumers.start();
                NatsServer.await(() -> handled.contains("before"));

                // Again, now with the consumers pulling: they must find their way back by themselves.
                server.getDockerClient().stopContainerCmd(server.getContainerId()).withTimeout(5).exec();
                NatsServer.await(() -> !connector.isConnected());
                server.getDockerClient().startContainerCmd(server.getContainerId()).exec();
                NatsServer.await(() -> publish(broker, "after") == null);
                NatsServer.await(Duration.ofSeconds(40), () -> handled.contains("after"));
                consumers.stop();
                assertThat(handled).doesNotContain("early", "while down").containsOnlyOnce("before");
            }
        }
    }

    private static String publish(NatsMessageBroker broker, String body) {
        return broker.publishEach(List.of(new Outgoing(Destination.ingest(), BrokerMessage.of(body)))).get(0);
    }
}
