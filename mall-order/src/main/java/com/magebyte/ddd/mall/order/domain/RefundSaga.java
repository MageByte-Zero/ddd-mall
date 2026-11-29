package com.magebyte.ddd.mall.order.domain;

/** 订单侧记录下一步。资金结果和订单回记各有自己的提交点。 */
public record RefundSaga(String actionId, String orderNo, String refundNo, String paymentNo,
                         long amountMinor, Phase phase, String evidence, int attempts,
                         String lastError, long version) {
    public enum Phase { WAITING_PAYMENT, RECORD_SUCCESS, RELEASE_QUOTA, SUCCEEDED, REJECTED }

    public boolean finished() {
        return phase == Phase.SUCCEEDED || phase == Phase.REJECTED;
    }
}
