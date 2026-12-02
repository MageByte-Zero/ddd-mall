package com.magebyte.ddd.mall.refundsubscriber;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;

record RefundCompletedV1(String eventId, String orderNo, String refundNo, String lineId,
                         long amountMinor, String currency) {
    static final String TYPE = "OrderPartialRefundCompleted";

    static RefundCompletedV1 parse(String payload, String key, ObjectMapper json) {
        JsonNode root;
        try {
            root = json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(payload);
        } catch (JsonProcessingException bad) {
            throw new IllegalArgumentException("Invalid refund event JSON", bad);
        }
        if (root == null || !root.isObject() || !TYPE.equals(field(root, "eventType", 64))
                || !root.path("schemaVersion").isIntegralNumber() || !root.path("schemaVersion").canConvertToInt()
                || root.path("schemaVersion").intValue() != 1) {
            throw new IllegalArgumentException("Unsupported refund contract");
        }
        String eventId = field(root, "eventId", 36);
        if (!eventId.equals(key) || !UUID.fromString(eventId).toString().equals(eventId)) {
            throw new IllegalArgumentException("Event key mismatch");
        }
        String occurredAt = field(root, "occurredAt", 40);
        if (!occurredAt.endsWith("Z")) throw new IllegalArgumentException("Event time must be UTC");
        try {
            Instant.parse(occurredAt);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException("Invalid event time", invalid);
        }
        JsonNode amount = root.path("amountMinor");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.longValue() <= 0) {
            throw new IllegalArgumentException("Invalid refund amount");
        }
        String currency = field(root, "currency", 3);
        if (!"CNY".equals(currency)) throw new IllegalArgumentException("Unsupported currency");
        return new RefundCompletedV1(eventId, field(root, "orderNo", 64), field(root, "refundNo", 64),
                field(root, "lineId", 64), amount.longValue(), currency);
    }

    private static String field(JsonNode root, String name, int max) {
        JsonNode field = root.path(name);
        if (!field.isTextual() || field.textValue().isBlank() || field.textValue().length() > max) {
            throw new IllegalArgumentException("Invalid refund event " + name);
        }
        return field.textValue();
    }
}
