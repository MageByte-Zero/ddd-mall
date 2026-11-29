package com.magebyte.ddd.mall.payment.domain;

public record RefundAction(String actionId, String orderNo, String refundNo, String paymentNo,
                           long amountMinor, Phase phase, String evidence) {
    public enum Phase { READY, CHECKING, SUCCEEDED, REJECTED }

    public boolean terminal() {
        return phase == Phase.SUCCEEDED || phase == Phase.REJECTED;
    }
}
