CREATE TABLE t_refund_saga (
    action_id CHAR(36) COLLATE utf8mb4_bin PRIMARY KEY,
    order_no VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    refund_no VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    payment_no VARCHAR(48) COLLATE utf8mb4_bin NOT NULL,
    amount_minor BIGINT NOT NULL,
    phase VARCHAR(24) NOT NULL,
    evidence VARCHAR(128),
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    last_error VARCHAR(96),
    version BIGINT NOT NULL DEFAULT 0,
    UNIQUE KEY uk_saga_application (order_no, refund_no),
    KEY idx_saga_due (phase, next_attempt_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
