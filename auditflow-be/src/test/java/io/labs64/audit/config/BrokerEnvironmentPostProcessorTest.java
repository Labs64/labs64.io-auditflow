package io.labs64.audit.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class BrokerEnvironmentPostProcessorTest {

    private final BrokerEnvironmentPostProcessor processor = new BrokerEnvironmentPostProcessor();

    private static StandardEnvironment environment(Map<String, Object> properties) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return environment;
    }

    private static List<String> excludes(StandardEnvironment environment) {
        return Binder.get(environment).bind(BrokerEnvironmentPostProcessor.EXCLUDE_PROPERTY, String[].class)
                .map(List::of).orElse(List.of());
    }

    @Test
    void rabbitmqKeepsBootsRabbitAutoConfiguration() {
        StandardEnvironment environment = environment(Map.of("auditflow.broker.type", "rabbitmq"));

        processor.postProcessEnvironment(environment, null);

        assertThat(excludes(environment)).isEmpty();
    }

    @Test
    void theDefaultIsRabbitmq() {
        StandardEnvironment environment = environment(Map.of());

        processor.postProcessEnvironment(environment, null);

        assertThat(excludes(environment)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "sqs", "nats" })
    void anotherBrokerExcludesBootsRabbitAutoConfigurationAndKeepsExistingExclusions(String type) {
        // The Helm chart's no-Redis setup lists its own exclusions as an indexed list.
        StandardEnvironment environment = environment(Map.of("auditflow.broker.type", type,
                "spring.autoconfigure.exclude[0]", "org.example.RedisAutoConfiguration"));

        processor.postProcessEnvironment(environment, null);

        assertThat(excludes(environment)).startsWith("org.example.RedisAutoConfiguration")
                .containsAll(BrokerEnvironmentPostProcessor.RABBIT_AUTO_CONFIGURATIONS);
    }

    @Test
    void everyExcludedAutoConfigurationExists() {
        // Boot ignores an unknown name in spring.autoconfigure.exclude, so a class it moved would silently stop being excluded.
        assertThat(BrokerEnvironmentPostProcessor.RABBIT_AUTO_CONFIGURATIONS)
                .allSatisfy(name -> assertThat(Class.forName(name)).isNotNull());
    }
}
