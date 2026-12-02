package com.magebyte.ddd.mall.order.domain;

import java.time.Instant;

/** 在订单成功回记部分退款的事务内登记要公开的事实。 */
public interface PartialRefundCompletionOutbox {
    void append(String orderNo, PartialRefund refund, Instant occurredAt);
}
