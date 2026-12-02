package com.magebyte.ddd.mall.order.infrastructure.messaging;

public interface RefundIntegrationPublisher {
    void publishRefundCompletion(String eventId, String storedJson);
}
