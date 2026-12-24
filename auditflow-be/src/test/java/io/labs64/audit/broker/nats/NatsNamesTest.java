package io.labs64.audit.broker.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.labs64.audit.broker.Destination;

class NatsNamesTest {

    private final NatsNames names = new NatsNames("labs64-audit-", "labs64.audit.");

    @Test
    void everyKindHasItsOwnStreamThatCapturesItsSubjects() {
        assertThat(Stream.of(Destination.Kind.values()).map(names::stream)).doesNotHaveDuplicates();
        assertThat(names.stream(Destination.Kind.INGEST)).isEqualTo("labs64-audit-ingest");
        assertThat(names.streamSubject(Destination.Kind.TENANT_DLQ)).isEqualTo("labs64.audit.dlq.*");
        assertThat(names.subject(Destination.tenantDlq("acme"))).isEqualTo("labs64.audit.dlq.acme");
    }

    @Test
    void aDelayGoesToItsRetryTier() {
        assertThat(names.subject(Destination.delay(Duration.ofSeconds(5)))).isEqualTo("labs64.audit.delay.5s");
        assertThat(names.subject(Destination.delay(Duration.ofSeconds(6)))).isEqualTo("labs64.audit.delay.30s");
        assertThat(names.subject(Destination.delay(Duration.ofDays(1)))).isEqualTo("labs64.audit.delay.10800s");
    }

    @Test
    void aTenantIdIsOneTokenAndNeverAWildcard() {
        List<String> tokens = Stream.of("a.b", "a_b", "a=2Eb", "a*", "a>", "a b", "ä", "_platform").map(NatsNames::token).toList();

        assertThat(tokens).doesNotHaveDuplicates().allMatch(t -> t.matches("[A-Za-z0-9_=-]+"));
        assertThat(tokens).startsWith("a=2Eb").endsWith("_platform");
    }

    @ParameterizedTest
    @ValueSource(strings = { "a.b", "a b", "a*" })
    void anInvalidStreamPrefixIsRefused(String prefix) {
        assertThatThrownBy(() -> new NatsNames(prefix, "")).hasMessageContaining("name-prefix");
    }

    @ParameterizedTest
    @ValueSource(strings = { ">", "a.*.", "a..b", ".a", "a b" })
    void anInvalidSubjectPrefixIsRefused(String prefix) {
        assertThatThrownBy(() -> new NatsNames("", prefix)).hasMessageContaining("subject-prefix");
    }
}
