CREATE TABLE t_refund_inbox (
    subscription_key VARCHAR(40) COLLATE utf8mb4_bin NOT NULL,
    event_id CHAR(36) COLLATE utf8mb4_bin NOT NULL,
    payload_sha CHAR(64) NOT NULL,
    processed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (subscription_key, event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE t_refund_notification_task (
    order_no VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    refund_no VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    line_id VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency CHAR(3) COLLATE utf8mb4_bin NOT NULL,
    first_event_id CHAR(36) COLLATE utf8mb4_bin NOT NULL,
    status VARCHAR(24) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (order_no, refund_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE t_refund_reconciliation_item LIKE t_refund_notification_task;
