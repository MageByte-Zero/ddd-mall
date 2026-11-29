package com.magebyte.ddd.mall.payment.domain;

/** 教学协议允许 NOT_FOUND 后重复提交同一个动作，同号异参由渠道拒绝。 */
public interface RefundChannel {
    enum Outcome { UNKNOWN, NOT_FOUND, SUCCEEDED, REJECTED, REVIEW }

    record Request(String actionId, String paymentNo, String channelTxnNo, long amountMinor, String currency) {}
    record Result(Outcome outcome, String evidence) {}

    Result refund(Request request);
    Result query(Request request);
}
