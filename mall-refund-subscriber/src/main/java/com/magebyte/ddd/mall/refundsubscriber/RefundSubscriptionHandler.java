package com.magebyte.ddd.mall.refundsubscriber;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RefundSubscriptionHandler {
    public static class Conflict extends RuntimeException {
        Conflict(String detail) { super(detail); }
    }

    private record PriorAction(String lineId, long amountMinor, String currency) {
        boolean matches(RefundCompletedV1 event) {
            return lineId.equals(event.lineId()) && amountMinor == event.amountMinor()
                    && currency.equals(event.currency());
        }
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RefundSubscription role;

    public RefundSubscriptionHandler(JdbcClient jdbc, ObjectMapper json,
                                     @Value("${ddd.refund.subscription-role}") RefundSubscription role) {
        this.jdbc = jdbc;
        this.json = json;
        this.role = role;
    }

    @Transactional
    public void record(String key, String payload) {
        RefundCompletedV1 event = RefundCompletedV1.parse(payload, key, json);
        String sha = digest(payload);
        jdbc.sql("""
                INSERT INTO t_refund_inbox(subscription_key,event_id,payload_sha) VALUES(:role,:eventId,:sha)
                ON DUPLICATE KEY UPDATE event_id=event_id
                """).param("role", role.key).param("eventId", event.eventId()).param("sha", sha).update();
        String savedSha = jdbc.sql("""
                SELECT payload_sha FROM t_refund_inbox WHERE subscription_key=:role AND event_id=:eventId FOR SHARE
                """).param("role", role.key).param("eventId", event.eventId()).query(String.class).single();
        if (!sha.equals(savedSha)) throw new Conflict("Event ID reused with a different payload");

        // Exactly one state transition per business application, including producer messages with a new event ID.
        jdbc.sql("""
                INSERT INTO %s(order_no,refund_no,line_id,amount_minor,currency,first_event_id,status)
                VALUES(:orderNo,:refundNo,:lineId,:amountMinor,:currency,:eventId,:status)
                ON DUPLICATE KEY UPDATE order_no=order_no
                """.formatted(role.table)).param("orderNo", event.orderNo()).param("refundNo", event.refundNo())
                .param("lineId", event.lineId()).param("amountMinor", event.amountMinor())
                .param("currency", event.currency()).param("eventId", event.eventId())
                .param("status", role.pendingStatus).update();
        PriorAction prior = jdbc.sql("""
                SELECT line_id,amount_minor,currency FROM %s WHERE order_no=:orderNo AND refund_no=:refundNo FOR SHARE
                """.formatted(role.table)).param("orderNo", event.orderNo()).param("refundNo", event.refundNo())
                .query(PriorAction.class).single();
        if (!prior.matches(event)) throw new Conflict("Refund identity reused with different business data");
    }

    RefundSubscription role() {
        return role;
    }

    private static String digest(String payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Missing SHA-256", impossible);
        }
    }
}
