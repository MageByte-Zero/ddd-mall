package com.magebyte.ddd.mall.payment.domain;

public interface RefundActionStore {
    RefundAction register(RefundAction action);
    RefundAction get(String actionId);
    boolean markChecking(String actionId);
    RefundAction record(String actionId, RefundAction.Phase phase, String evidence);
}
