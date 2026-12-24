package io.labs64.audit.broker.nats;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/** A real NATS server with JetStream, of the version docker-compose-nats.yml runs. */
class NatsServer extends GenericContainer<NatsServer> {

    static final int PORT = 4222;

    NatsServer(String... arguments) {
        super(image());
        String[] command = new String[arguments.length + 3];
        command[0] = "--jetstream";
        command[1] = "--store_dir";
        command[2] = "/data";
        System.arraycopy(arguments, 0, command, 3, arguments.length);
        withCommand(command);
        withExposedPorts(PORT);
        waitingFor(Wait.forLogMessage(".*Server is ready.*", 1));
    }

    /** The compose file is the one owner of the version (Renovate moves it). */
    private static String image() {
        try {
            Matcher m = Pattern.compile("image: (nats:\\S+)").matcher(Files.readString(Path.of("../docker-compose-nats.yml")));
            if (!m.find()) {
                throw new IllegalStateException("No nats image in docker-compose-nats.yml");
            }
            return m.group(1);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String url() {
        return "nats://" + getHost() + ":" + getMappedPort(PORT);
    }

    /** Settings as Spring binds them; keys below {@code auditflow.broker.nats}. */
    static NatsBrokerProperties properties(String url, Map<String, String> settings) {
        Map<String, String> all = new HashMap<>();
        all.put("n.servers", url);
        all.put("n.reconnect-wait", "PT0.2S");
        all.put("n.connection-timeout", "PT2S");
        all.put("n.consumers.wait-time", "PT1S");
        settings.forEach((k, v) -> all.put("n." + k, v));
        return new Binder(List.of(new MapConfigurationPropertySource(all)), null,
                org.springframework.boot.convert.ApplicationConversionService.getSharedInstance())
                .bindOrCreate("n", NatsBrokerProperties.class);
    }

    static NatsConnector connect(NatsBrokerProperties properties) {
        NatsConnector connector = new NatsConnector(NatsBrokerConfiguration.options(properties,
                new DefaultSslBundleRegistry(), true));
        connector.start();
        await(connector::isConnected);
        return connector;
    }

    static void await(java.util.function.BooleanSupplier condition) {
        await(Duration.ofSeconds(20), condition);
    }

    static void await(Duration timeout, java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition not met within " + timeout);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
