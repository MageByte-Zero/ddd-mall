package com.magebyte.ddd.mall.order.infrastructure.messaging;

import java.util.UUID;

/** 公开的 v1 载荷，独立于聚合和渠道对象。 */
public record OrderPartialRefundCompleted(String eventId, String eventType, int schemaVersion,
                                          String occurredAt, String orderNo, String refundNo,
                                          String lineId, long amountMinor, String currency) {
    public static final String TYPE = "OrderPartialRefundCompleted";

    public static OrderPartialRefundCompleted v1(String occurredAt, String orderNo, String refundNo,
                                                  String lineId, long amountMinor) {
        return new OrderPartialRefundCompleted(UUID.randomUUID().toString(), TYPE, 1, occurredAt,
                orderNo, refundNo, lineId, amountMinor, "CNY");
    }
}
