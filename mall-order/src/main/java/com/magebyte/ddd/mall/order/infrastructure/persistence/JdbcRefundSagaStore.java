package com.magebyte.ddd.mall.order.infrastructure.persistence;

import com.magebyte.ddd.mall.order.domain.RefundSaga;
import com.magebyte.ddd.mall.order.domain.RefundSagaStore;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcRefundSagaStore implements RefundSagaStore {
    private final JdbcClient jdbc;

    public JdbcRefundSagaStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<String> acceptedPaymentNo(String orderNo) {
        return jdbc.sql("SELECT payment_no FROM t_payment_acceptance WHERE order_no=:orderNo AND outcome='ACCEPTED'")
                .param("orderNo", orderNo).query(String.class).optional();
    }

    @Override
    public Optional<RefundSaga> find(String orderNo, String refundNo) {
        return jdbc.sql("SELECT * FROM t_refund_saga WHERE order_no=:orderNo AND refund_no=:refundNo")
                .param("orderNo", orderNo).param("refundNo", refundNo).query(RefundSaga.class).optional();
    }

    @Override
    public List<RefundSaga> due(int maxAttempts) {
        return jdbc.sql("""
                SELECT * FROM t_refund_saga
                WHERE phase IN ('WAITING_PAYMENT','RECORD_SUCCESS','RELEASE_QUOTA')
                  AND attempts < :max AND next_attempt_at <= CURRENT_TIMESTAMP(6)
                ORDER BY next_attempt_at, action_id LIMIT 20
                """).param("max", maxAttempts).query(RefundSaga.class).list();
    }

    @Override
    public void insert(RefundSaga saga) {
        jdbc.sql("""
                INSERT INTO t_refund_saga(action_id,order_no,refund_no,payment_no,amount_minor,phase)
                VALUES(:actionId,:orderNo,:refundNo,:paymentNo,:amountMinor,:phaseName)
                """).param("actionId", saga.actionId()).param("orderNo", saga.orderNo())
                .param("refundNo", saga.refundNo()).param("paymentNo", saga.paymentNo())
                .param("amountMinor", saga.amountMinor()).param("phaseName", saga.phase().name()).update();
    }

    @Override
    public boolean claim(RefundSaga saga, int maxAttempts, long delayMs) {
        return jdbc.sql("""
                UPDATE t_refund_saga SET attempts=attempts+1,version=version+1,
                    next_attempt_at=TIMESTAMPADD(MICROSECOND,:delayMicros,CURRENT_TIMESTAMP(6))
                WHERE action_id=:actionId AND version=:version AND attempts<:max
                  AND next_attempt_at<=CURRENT_TIMESTAMP(6)
                """).param("actionId", saga.actionId()).param("version", saga.version()).param("max", maxAttempts)
                .param("delayMicros", Math.multiplyExact(delayMs, 1000L)).update() == 1;
    }

    @Override
    public boolean move(RefundSaga saga, RefundSaga.Phase phase, String evidence) {
        return jdbc.sql("""
                UPDATE t_refund_saga SET phase=:phaseName,evidence=:receipt,attempts=0,last_error=NULL,
                    version=version+1,next_attempt_at=CURRENT_TIMESTAMP(6)
                WHERE action_id=:actionId AND version=:version
                """).param("actionId", saga.actionId()).param("version", saga.version()).param("phaseName", phase.name()).param("receipt", evidence).update() == 1;
    }

    @Override
    public void retry(RefundSaga saga, String reason, Integer pauseAt) {
        jdbc.sql("""
                UPDATE t_refund_saga SET last_error=:reason, attempts=COALESCE(:pauseAt,attempts)
                WHERE action_id=:actionId AND version=:version
                """).param("actionId", saga.actionId()).param("version", saga.version()).param("reason", reason).param("pauseAt", pauseAt).update();
    }

    @Override
    public boolean resume(RefundSaga saga, int maxAttempts) {
        return jdbc.sql("""
                UPDATE t_refund_saga SET attempts=0,version=version+1,next_attempt_at=CURRENT_TIMESTAMP(6)
                WHERE action_id=:actionId AND version=:version AND attempts>=:max
                  AND next_attempt_at<=CURRENT_TIMESTAMP(6)
                """).param("actionId", saga.actionId()).param("version", saga.version()).param("max", maxAttempts).update() == 1;
    }
}
