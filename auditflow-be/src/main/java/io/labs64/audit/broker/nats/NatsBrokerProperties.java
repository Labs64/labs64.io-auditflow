package io.labs64.audit.broker.nats;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.StringUtils;

/**
 * {@code auditflow.broker.nats.*}: the NATS JetStream adapter ({@code auditflow.broker.type=nats}).
 * Each key is explained in {@code application.yml}. A combination that would lose events silently is
 * refused here, at startup.
 */
@ConfigurationProperties(prefix = "auditflow.broker.nats")
public record NatsBrokerProperties(
        @DefaultValue("nats://localhost:4222") List<String> servers,
        @DefaultValue Auth auth,
        @DefaultValue Tls tls,
        @DefaultValue("PT5S") Duration connectionTimeout,
        @DefaultValue("PT2S") Duration reconnectWait,
        @DefaultValue("PT30S") Duration pingInterval,
        @DefaultValue Streams streams,
        @DefaultValue Consumers consumers,
        @DefaultValue("PT15S") Duration metricsInterval) {

    public enum Retention {
        /** A message is removed once it was handled. */
        WORKQUEUE,
        /** A message stays until {@code ingest-max-age}, so it can be replayed. */
        LIMITS
    }

    public enum Storage {
        FILE, MEMORY
    }

    public NatsBrokerProperties {
        if (servers.isEmpty()) {
            throw new IllegalArgumentException("auditflow.broker.nats.servers must name at least one server");
        }
        for (String server : servers) {
            if (server.contains("@")) {
                // It would end up in logs and health details with the URL. Do not quote it here either.
                throw new IllegalArgumentException("auditflow.broker.nats.servers must not contain credentials; "
                        + "use auditflow.broker.nats.auth.*");
            }
        }
    }

    /** At most one mechanism; a client certificate ({@code tls.bundle}) can stand alone or come on top. */
    public record Auth(String username, String password, String token, String credentials, String credentialsFile,
                       String nkeySeed) {

        public Auth {
            int mechanisms = 0;
            for (String value : new String[] { username, token, credentials, credentialsFile, nkeySeed }) {
                mechanisms += StringUtils.hasText(value) ? 1 : 0;
            }
            if (mechanisms > 1) {
                throw new IllegalArgumentException("auditflow.broker.nats.auth.* must set only one of username/password, "
                        + "token, credentials, credentials-file and nkey-seed");
            }
            if (StringUtils.hasText(username) != StringUtils.hasText(password)) {
                throw new IllegalArgumentException("auditflow.broker.nats.auth needs both username and password");
            }
        }

        boolean configured() {
            return StringUtils.hasText(username) || StringUtils.hasText(token) || StringUtils.hasText(credentials)
                    || StringUtils.hasText(credentialsFile) || StringUtils.hasText(nkeySeed);
        }

        /** Never the values: a record would print them. */
        @Override
        public String toString() {
            return "Auth[configured=" + configured() + "]";
        }
    }

    public record Tls(@DefaultValue("false") boolean enabled, String bundle,
                      @DefaultValue("false") boolean handshakeFirst) {
    }

    public record Streams(
            @DefaultValue("true") boolean create,
            @DefaultValue("labs64-audit-") String namePrefix,
            @DefaultValue("labs64.audit.") String subjectPrefix,
            @DefaultValue("1") int replicas,
            @DefaultValue("file") Storage storage,
            @DefaultValue("-1") long maxBytes,
            @DefaultValue("workqueue") Retention ingestRetention,
            @DefaultValue("P7D") Duration ingestMaxAge,
            @DefaultValue("PT0S") Duration dlqMaxAge) {

        public Streams {
            if (ingestRetention == Retention.LIMITS && !ingestMaxAge.isPositive()) {
                throw new IllegalArgumentException("auditflow.broker.nats.streams.ingest-max-age must be positive with "
                        + "ingest-retention=limits, or the ingest stream grows without bound");
            }
        }
    }

    public record Consumers(
            @DefaultValue("auditflow-ingest") String ingestDurable,
            Instant ingestStartTime,
            @DefaultValue("PT5S") Duration waitTime,
            @DefaultValue("PT1M") Duration ingestAckWait,
            @DefaultValue("PT10M") Duration deliveryAckWait,
            @DefaultValue("5000") int maxAckPending) {
    }
}
