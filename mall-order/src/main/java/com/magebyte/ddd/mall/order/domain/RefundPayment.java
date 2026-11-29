package com.magebyte.ddd.mall.order.domain;

public interface RefundPayment {
    enum Outcome { PENDING, SUCCEEDED, REJECTED, REVIEW }

    record Result(String actionId, String orderNo, String refundNo, String paymentNo, long amountMinor,
                  Outcome outcome, String evidence) {
        public boolean matches(RefundSaga saga) {
            return saga.actionId().equals(actionId) && saga.orderNo().equals(orderNo)
                    && saga.refundNo().equals(refundNo) && saga.paymentNo().equals(paymentNo)
                    && saga.amountMinor() == amountMinor;
        }
    }

    Result advance(RefundSaga saga);
}
