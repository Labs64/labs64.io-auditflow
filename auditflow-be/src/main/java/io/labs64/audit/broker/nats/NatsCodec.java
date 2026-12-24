package io.labs64.audit.broker.nats;

import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.labs64.audit.broker.BrokerMessage;
import io.nats.client.Message;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsMessage;

/**
 * Maps a {@link BrokerMessage} to a NATS message and back. NATS header values are printable ASCII strings
 * while ours are numbers and free text (error messages), so all of them travel as one ASCII JSON header
 * ({@link #HEADERS}).
 *
 * <p>The application message id is deliberately not sent as {@code Nats-Msg-Id}: JetStream would drop a
 * second message with the same id within its duplicate window, and a retry, a deferral or a DLQ replay of a
 * delivery is exactly that.</p>
 */
final class NatsCodec {

    static final String HEADERS = "x-auditflow-headers";
    static final String MESSAGE_ID = "x-auditflow-message-id";
    /** Adapter-internal: epoch millis before which a delayed delivery stays parked. */
    static final String NOT_BEFORE = "x-auditflow-not-before";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };

    private NatsCodec() {
    }

    static Message encode(String subject, BrokerMessage message, long notBefore) {
        Headers headers = new Headers();
        if (!message.headers().isEmpty()) {
            headers.put(HEADERS, toJson(message.headers()));
        }
        if (message.messageId() != null) {
            headers.put(MESSAGE_ID, message.messageId());
        }
        if (notBefore > 0) {
            headers.put(NOT_BEFORE, Long.toString(notBefore));
        }
        return NatsMessage.builder().subject(subject).headers(headers).data(message.body()).build();
    }

    /** Bytes that count against the server's {@code max_payload}. */
    static int size(Message encoded) {
        return encoded.getData().length + encoded.getHeaders().serializedLength();
    }

    static BrokerMessage decode(byte[] body, Headers natsHeaders) {
        Map<String, Object> headers = new LinkedHashMap<>();
        String json = first(natsHeaders, HEADERS);
        if (json != null) {
            try {
                headers.putAll(JSON.readValue(json, MAP));
            } catch (Exception e) {
                // Not ours or corrupt: the body still reaches the application, which dead-letters it.
            }
        }
        return new BrokerMessage(body == null ? new byte[0] : body, headers, first(natsHeaders, MESSAGE_ID));
    }

    static long notBefore(Headers headers) {
        String value = first(headers, NOT_BEFORE);
        try {
            return value == null ? 0 : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String first(Headers headers, String name) {
        return headers == null ? null : headers.getFirst(name);
    }

    private static String toJson(Map<String, Object> headers) {
        try {
            return JSON.writer().with(JsonGenerator.Feature.ESCAPE_NON_ASCII).writeValueAsString(headers);
        } catch (Exception e) {
            throw new IllegalArgumentException("Headers are not serialisable: " + e.getMessage(), e);
        }
    }
}
