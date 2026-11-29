CREATE TABLE t_refund_action (
    action_id CHAR(36) COLLATE utf8mb4_bin PRIMARY KEY,
    order_no VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    refund_no VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    payment_no VARCHAR(48) COLLATE utf8mb4_bin NOT NULL,
    amount_minor BIGINT NOT NULL,
    phase VARCHAR(24) NOT NULL,
    evidence VARCHAR(128),
    UNIQUE KEY uk_refund_action_application (order_no, refund_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
