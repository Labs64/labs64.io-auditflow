package io.labs64.audit.broker.nats;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;

import javax.net.ssl.SSLContext;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import io.labs64.audit.broker.IngestConsumer;
import io.labs64.audit.delivery.DeliveryWorker;
import io.micrometer.core.instrument.MeterRegistry;
import io.nats.client.Nats;
import io.nats.client.Options;

/**
 * The NATS JetStream adapter ({@code auditflow.broker.type=nats}): one connection, {@link NatsMessageBroker}, the
 * consumers of both stages and of the retry delays, and health and metrics. Spring Boot's RabbitMQ
 * auto-configuration is switched off in this mode ({@code BrokerEnvironmentPostProcessor}).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "auditflow.broker.type", havingValue = NatsMessageBroker.TYPE)
@EnableConfigurationProperties(NatsBrokerProperties.class)
public class NatsBrokerConfiguration {

    @Bean(initMethod = "start", destroyMethod = "close")
    NatsConnector natsConnector(NatsBrokerProperties properties, SslBundles sslBundles,
                                @Value("${spring.application.name:auditflow}") String name,
                                @Value("${auditflow.broker.allow-default-credentials:false}") boolean allowAnonymous) {
        return new NatsConnector(options(properties, sslBundles, allowAnonymous).connectionName(name));
    }

    /**
     * Refuses a connection without any authentication, which a NATS server accepts by default: fine on a laptop and
     * nowhere else, so a local stack says so itself, as it does for RabbitMQ's guest/guest.
     */
    static Options.Builder options(NatsBrokerProperties properties, SslBundles sslBundles, boolean allowAnonymous) {
        Options.Builder options = Options.builder()
                .servers(properties.servers().toArray(String[]::new))
                .connectionTimeout(properties.connectionTimeout())
                .reconnectWait(properties.reconnectWait())
                .pingInterval(properties.pingInterval());

        NatsBrokerProperties.Tls tls = properties.tls();
        boolean clientCertificate = false;
        if (StringUtils.hasText(tls.bundle())) {
            SslBundle bundle = sslBundles.getBundle(tls.bundle());
            clientCertificate = bundle.getStores().getKeyStore() != null;
            options.sslContext(bundle.createSslContext());
        } else if (tls.enabled()) {
            try {
                options.sslContext(SSLContext.getDefault());
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("No default TLS context", e);
            }
        }
        if (tls.handshakeFirst()) {
            options.tlsFirst();
        }

        NatsBrokerProperties.Auth auth = properties.auth();
        if (StringUtils.hasText(auth.username())) {
            options.userInfo(auth.username(), auth.password());
        } else if (StringUtils.hasText(auth.token())) {
            options.token(auth.token().toCharArray());
        } else if (StringUtils.hasText(auth.credentials())) {
            options.authHandler(Nats.staticCredentials(auth.credentials().getBytes(StandardCharsets.UTF_8)));
        } else if (StringUtils.hasText(auth.credentialsFile())) {
            options.authHandler(Nats.credentials(auth.credentialsFile())); // read again on every (re)connect
        } else if (StringUtils.hasText(auth.nkeySeed())) {
            options.authHandler(Nats.staticCredentials(null, auth.nkeySeed().trim().toCharArray()));
        } else if (!clientCertificate && !allowAnonymous) {
            throw new IllegalStateException("NATS has no authentication configured. Set auditflow.broker.nats.auth.* from a "
                    + "secret or a client certificate in auditflow.broker.nats.tls.bundle, or, on a local stack only, "
                    + "AUDITFLOW_BROKER_ALLOW_DEFAULT_CREDENTIALS=true.");
        }
        return options;
    }

    @Bean
    NatsTopology natsTopology(NatsConnector connector, NatsBrokerProperties properties) {
        return new NatsTopology(connector, properties);
    }

    @Bean
    NatsMessageBroker natsMessageBroker(NatsConnector connector, NatsTopology topology,
                                        @Value("${auditflow.broker.confirm-timeout:PT5S}") Duration publishTimeout) {
        return new NatsMessageBroker(connector, topology, publishTimeout);
    }

    @Bean
    NatsConsumers natsConsumers(NatsMessageBroker broker, NatsTopology topology, NatsBrokerProperties properties,
                                IngestConsumer ingestConsumer, DeliveryWorker deliveryWorker,
                                @Value("${auditflow.ingest.concurrency:8}") int ingestConcurrency,
                                @Value("${auditflow.delivery.enabled:true}") boolean deliveryEnabled,
                                @Value("${auditflow.delivery.concurrency:4}") int deliveryConcurrency,
                                @Value("${auditflow.delivery.batch-size:50}") int batchSize,
                                @Value("${auditflow.delivery.batch-receive-timeout:PT1S}") Duration receiveTimeout,
                                @Value("${auditflow.delivery.batch-window:PT0S}") Duration batchWindow) {
        return new NatsConsumers(broker, topology, properties.consumers(), ingestConsumer, deliveryWorker,
                ingestConcurrency, new NatsConsumers.DeliverySettings(deliveryEnabled, deliveryConcurrency, batchSize,
                        receiveTimeout, batchWindow));
    }

    /** {@code nats} in /actuator/health, and the {@code auditflow.nats.*} metrics. */
    @Bean(destroyMethod = "close")
    NatsMonitor natsHealthIndicator(NatsConnector connector, NatsTopology topology, NatsBrokerProperties properties,
                                    MeterRegistry registry) {
        return new NatsMonitor(connector, topology, registry, properties.metricsInterval());
    }
}
