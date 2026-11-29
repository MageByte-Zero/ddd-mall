package com.magebyte.ddd.mall.payment.infrastructure;

import com.magebyte.ddd.mall.payment.domain.RefundAction;
import com.magebyte.ddd.mall.payment.domain.RefundActionStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcRefundActionStore implements RefundActionStore {
    private final JdbcClient jdbc;

    public JdbcRefundActionStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public RefundAction register(RefundAction action) {
        jdbc.sql("""
                INSERT INTO t_refund_action(action_id,order_no,refund_no,payment_no,amount_minor,phase)
                VALUES(:actionId,:orderNo,:refundNo,:paymentNo,:amountMinor,'READY')
                ON DUPLICATE KEY UPDATE action_id=action_id
                """).paramSource(action).update();
        return jdbc.sql("""
                SELECT * FROM t_refund_action WHERE action_id=:actionId OR (order_no=:orderNo AND refund_no=:refundNo)
                ORDER BY (action_id=:actionId) DESC LIMIT 1
                """)
                .paramSource(action).query(RefundAction.class).optional()
                .orElseThrow(() -> new IllegalStateException("退款动作未保存"));
    }

    @Override
    public RefundAction get(String actionId) {
        return jdbc.sql("SELECT * FROM t_refund_action WHERE action_id=:actionId")
                .param("actionId", actionId).query(RefundAction.class).single();
    }

    @Override
    public boolean markChecking(String actionId) {
        return jdbc.sql("UPDATE t_refund_action SET phase='CHECKING' WHERE action_id=:actionId AND phase='READY'")
                .param("actionId", actionId).update() == 1;
    }

    @Override
    public RefundAction record(String actionId, RefundAction.Phase phase, String evidence) {
        jdbc.sql("""
                UPDATE t_refund_action SET phase=:phase,evidence=:evidence
                WHERE action_id=:actionId AND phase='CHECKING'
                """).param("actionId", actionId).param("phase", phase.name()).param("evidence", evidence).update();
        return get(actionId);
    }
}
