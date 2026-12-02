package com.magebyte.ddd.mall.refundsubscriber;

enum RefundSubscription {
    AFTER_SALES("refund-after-sales-v1", "t_refund_notification_task", "TO_NOTIFY"),
    FINANCE("refund-finance-v1", "t_refund_reconciliation_item", "TO_RECONCILE");

    final String key;
    final String table;
    final String pendingStatus;

    RefundSubscription(String key, String table, String pendingStatus) {
        this.key = key;
        this.table = table;
        this.pendingStatus = pendingStatus;
    }
}
