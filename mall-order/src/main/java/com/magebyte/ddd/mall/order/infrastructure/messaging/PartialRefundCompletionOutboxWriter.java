package com.magebyte.ddd.mall.order.infrastructure.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.magebyte.ddd.mall.order.domain.PartialRefund;
import com.magebyte.ddd.mall.order.domain.PartialRefundCompletionOutbox;
import com.magebyte.ddd.mall.order.infrastructure.persistence.OutboxEventDO;
import com.magebyte.ddd.mall.order.infrastructure.persistence.OutboxEventMapper;
import java.time.Instant;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class PartialRefundCompletionOutboxWriter implements PartialRefundCompletionOutbox {
    private final OutboxEventMapper rows;
    private final ObjectMapper json;

    public PartialRefundCompletionOutboxWriter(OutboxEventMapper rows, ObjectMapper json) {
        this.rows = rows;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    @Override
    public void append(String orderNo, PartialRefund refund, Instant occurredAt) {
        long amountMinor = refund.amount().amount().movePointRight(2).longValueExact();
        var event = OrderPartialRefundCompleted.v1(occurredAt.toString(), orderNo, refund.refundNo(),
                refund.lineId(), amountMinor);
        var row = new OutboxEventDO();
        row.setEventId(event.eventId());
        row.setAggregateType("Order");
        row.setAggregateId(orderNo);
        row.setEventType(event.eventType());
        try {
            row.setPayload(json.writeValueAsString(event));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("部分退款事件无法序列化", invalid);
        }
        row.setStatus(OutboxEventDO.STATUS_PENDING);
        row.setRetryCount(0);
        rows.insert(row);
    }
}
