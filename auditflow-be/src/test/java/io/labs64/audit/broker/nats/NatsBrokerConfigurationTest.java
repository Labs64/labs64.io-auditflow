package io.labs64.audit.broker.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import io.labs64.audit.broker.IngestConsumer;
import io.labs64.audit.broker.MessageBroker;
import io.labs64.audit.delivery.DeliveryWorker;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** Wiring with the shipped application.yml, without a server: nothing here needs one to start. */
class NatsBrokerConfigurationTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            // As SpringApplication does: durations in @Value.
            .withInitializer(c -> c.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
            .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class))
            .withUserConfiguration(NatsBrokerConfiguration.class)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(IngestConsumer.class, () -> mock(IngestConsumer.class))
            .withBean(DeliveryWorker.class, () -> mock(DeliveryWorker.class))
            .withPropertyValues("auditflow.broker.nats.servers=nats://localhost:1",
                    "RABBITMQ_USERNAME=x", "RABBITMQ_PASSWORD=x");

    @Test
    void theShippedDefaultsMatchTheOnesInTheCode() {
        context.withPropertyValues("auditflow.broker.type=nats", "AUDITFLOW_BROKER_ALLOW_DEFAULT_CREDENTIALS=true").run(c -> {
            NatsBrokerProperties shipped = c.getBean(NatsBrokerProperties.class);
            NatsBrokerProperties defaults = NatsServer.properties("nats://localhost:1",
                    Map.of("consumers.wait-time", "PT5S"));
            assertThat(shipped.streams()).isEqualTo(defaults.streams());
            assertThat(shipped.consumers()).isEqualTo(defaults.consumers());
            assertThat(shipped.auth().configured()).isFalse();
        });
    }

    @Test
    void anUnreachableServerDoesNotFailTheStartAndIsReportedDown() {
        context.withPropertyValues("auditflow.broker.type=nats", "auditflow.broker.nats.auth.username=u",
                "auditflow.broker.nats.auth.password=p", "auditflow.broker.nats.consumers.wait-time=PT1S").run(c -> {
            assertThat(c).hasNotFailed().hasSingleBean(MessageBroker.class);
            assertThat(c.getBean(NatsMonitor.class).health().getStatus().getCode()).isEqualTo("DOWN");
            assertThat(c.getBean(MeterRegistry.class).get("auditflow.nats.connected").gauge().value()).isZero();
        });
    }

    @Test
    void anotherBrokerKeepsNatsOut() {
        context.withPropertyValues("auditflow.broker.type=sqs")
                .run(c -> assertThat(c).hasNotFailed().doesNotHaveBean(NatsConnector.class));
        context.run(c -> assertThat(c).hasNotFailed().doesNotHaveBean(NatsConnector.class));
    }

    @Test
    void noAuthenticationStopsTheStart() {
        context.withPropertyValues("auditflow.broker.type=nats")
                .run(c -> assertThat(c).getFailure().rootCause().hasMessageContaining("no authentication configured"));
    }

    @Test
    void combinationsThatCannotWorkAreRefused() {
        assertRefused(Map.of("auth.username", "u"), "both username and password");
        assertRefused(Map.of("auth.username", "u", "auth.password", "p", "auth.token", "t"), "only one of");
        assertRefused(Map.of("streams.ingest-retention", "limits", "streams.ingest-max-age", "PT0S"), "ingest-max-age");
        assertThatThrownBy(() -> NatsServer.properties("nats://user:s3cret@host:4222", Map.of())).rootCause()
                .hasMessageContaining("must not contain credentials").hasMessageNotContaining("s3cret");
    }

    @Test
    void secretsAreNotPrinted() {
        NatsBrokerProperties p = NatsServer.properties("nats://h:1", Map.of("auth.username", "u", "auth.password", "s3cret"));

        assertThat(p.toString()).doesNotContain("s3cret");
    }

    @Test
    void theReplayStartIsAnInstant() {
        NatsBrokerProperties p = NatsServer.properties("nats://h:1", Map.of("consumers.ingest-start-time", "2026-12-01T00:00:00Z"));

        assertThat(p.consumers().ingestStartTime()).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
        assertThat(p.streams().ingestMaxAge()).isEqualTo(Duration.ofDays(7));
    }

    private static void assertRefused(Map<String, String> settings, String message) {
        assertThatThrownBy(() -> NatsServer.properties("nats://h:1", settings)).rootCause().hasMessageContaining(message);
    }
}
