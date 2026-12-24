package io.labs64.audit.broker.nats;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Pattern;

import io.labs64.audit.broker.Destination;
import io.labs64.audit.delivery.RetryPolicy;

/**
 * Stream and subject names of the NATS adapter. One stream per kind of destination; the delay stream has
 * one subject per retry tier, the DLQ stream one per tenant:
 *
 * <pre>
 * stream                  subject
 * &lt;name&gt;ingest            &lt;subject&gt;ingest
 * &lt;name&gt;ingest-dlq        &lt;subject&gt;ingest-dlq
 * &lt;name&gt;delivery          &lt;subject&gt;delivery
 * &lt;name&gt;delay             &lt;subject&gt;delay.5s … &lt;subject&gt;delay.10800s
 * &lt;name&gt;dlq               &lt;subject&gt;dlq.&lt;tenant&gt;
 * &lt;name&gt;quarantine        &lt;subject&gt;quarantine
 * </pre>
 */
public final class NatsNames {

    private static final Pattern STREAM_PREFIX = Pattern.compile("[A-Za-z0-9_-]{0,64}");
    private static final Pattern SUBJECT_PREFIX = Pattern.compile("([A-Za-z0-9_-]+\\.)*[A-Za-z0-9_-]*");

    private final String streamPrefix;
    private final String subjectPrefix;

    public NatsNames(String streamPrefix, String subjectPrefix) {
        if (streamPrefix == null || !STREAM_PREFIX.matcher(streamPrefix).matches()) {
            throw new IllegalArgumentException("auditflow.broker.nats.streams.name-prefix must be at most 64 characters "
                    + "of [A-Za-z0-9_-], was '" + streamPrefix + "'");
        }
        if (subjectPrefix == null || !SUBJECT_PREFIX.matcher(subjectPrefix).matches()) {
            throw new IllegalArgumentException("auditflow.broker.nats.streams.subject-prefix must be dot-separated tokens "
                    + "of [A-Za-z0-9_-], was '" + subjectPrefix + "'");
        }
        this.streamPrefix = streamPrefix;
        this.subjectPrefix = subjectPrefix;
    }

    public String stream(Destination.Kind kind) {
        return streamPrefix + base(kind);
    }

    /** The subjects a stream captures. */
    String streamSubject(Destination.Kind kind) {
        return switch (kind) {
            case DELAY, TENANT_DLQ -> subjectPrefix + base(kind) + ".*";
            default -> subjectPrefix + base(kind);
        };
    }

    public String subject(Destination destination) {
        return switch (destination.kind()) {
            case DELAY -> delaySubject(RetryPolicy.tierFor(destination.delay()));
            case TENANT_DLQ -> subjectPrefix + "dlq." + token(destination.tenantId());
            default -> subjectPrefix + base(destination.kind());
        };
    }

    String delaySubject(Duration tier) {
        return subjectPrefix + "delay." + tier.toSeconds() + "s";
    }

    private static String base(Destination.Kind kind) {
        return switch (kind) {
            case INGEST -> "ingest";
            case INGEST_DLQ -> "ingest-dlq";
            case DELIVERY -> "delivery";
            case DELAY -> "delay";
            case TENANT_DLQ -> "dlq";
            case QUARANTINE -> "quarantine";
        };
    }

    /**
     * A tenant id as one subject token. A tenant id may contain {@code .}, which separates tokens (and the
     * wildcards {@code *} and {@code >} would address other tenants), so everything outside
     * {@code [A-Za-z0-9_-]} becomes {@code =XX} (hex). Reversible, so distinct tenants never share a subject.
     */
    static String token(String tenantId) {
        StringBuilder out = new StringBuilder(tenantId.length());
        for (byte b : tenantId.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                out.append(c);
            } else {
                out.append(String.format("=%02X", (int) c));
            }
        }
        return out.toString();
    }
}
