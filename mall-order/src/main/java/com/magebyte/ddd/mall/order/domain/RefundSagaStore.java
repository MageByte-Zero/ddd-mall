package com.magebyte.ddd.mall.order.domain;

import java.util.List;
import java.util.Optional;

public interface RefundSagaStore {
    Optional<String> acceptedPaymentNo(String orderNo);
    Optional<RefundSaga> find(String orderNo, String refundNo);
    List<RefundSaga> due(int maxAttempts);
    void insert(RefundSaga saga);
    boolean claim(RefundSaga saga, int maxAttempts, long delayMs);
    boolean move(RefundSaga saga, RefundSaga.Phase phase, String evidence);
    void retry(RefundSaga saga, String reason, Integer pauseAt);
    boolean resume(RefundSaga saga, int maxAttempts);
}
