package com.magebyte.ddd.mall.order.infrastructure.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.magebyte.ddd.mall.order.domain.Money;
import com.magebyte.ddd.mall.order.domain.OrderStatus;
import com.magebyte.ddd.mall.order.domain.PartialRefund;
import com.magebyte.ddd.mall.order.domain.RefundResult;
import com.magebyte.ddd.mall.order.infrastructure.persistence.OutboxEventDO;
import com.magebyte.ddd.mall.order.infrastructure.persistence.OutboxEventMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class PartialRefundCompletionContractTest {
    @Test
    void r2_exposes_this_application_and_its_order_recording_time() throws Exception {
        var mapper = mock(OutboxEventMapper.class);
        var json = new ObjectMapper();
        var writer = new PartialRefundCompletionOutboxWriter(mapper, json);
        var amount = Money.of(new BigDecimal("50.00"));
        var confirmed = new RefundResult("R2", amount, RefundResult.Outcome.SUCCEEDED, "channel-r2");
        var refund = new PartialRefund("R2", "line-b", 1, amount, "退一根", OrderStatus.SHIPPED, confirmed);
        var recordedAt = Instant.parse("2026-12-07T03:00:00Z");

        writer.append("order-150", refund, recordedAt);

        var row = ArgumentCaptor.forClass(OutboxEventDO.class);
        verify(mapper).insert(row.capture());
        var event = json.readTree(row.getValue().getPayload());
        assertAll(
                () -> assertEquals("OrderPartialRefundCompleted", event.path("eventType").asText()),
                () -> assertEquals(1, event.path("schemaVersion").asInt()),
                () -> assertEquals(row.getValue().getEventId(), UUID.fromString(event.path("eventId").asText()).toString()),
                () -> assertEquals("order-150", event.path("orderNo").asText()),
                () -> assertEquals("R2", event.path("refundNo").asText()),
                () -> assertEquals("line-b", event.path("lineId").asText()),
                () -> assertEquals("CNY", event.path("currency").asText()),
                () -> assertEquals(5000L, event.path("amountMinor").longValue(), "R2 本笔退款金额（分）"),
                () -> assertEquals("2026-12-07T03:00:00Z", event.path("occurredAt").asText()));
    }
}
