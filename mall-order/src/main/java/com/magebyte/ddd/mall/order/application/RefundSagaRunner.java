package com.magebyte.ddd.mall.order.application;

import com.magebyte.ddd.mall.order.domain.RefundPayment;
import com.magebyte.ddd.mall.order.domain.RefundSaga;
import com.magebyte.ddd.mall.order.domain.RefundSagaStore;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class RefundSagaRunner {
    private static final Logger LOG = LoggerFactory.getLogger(RefundSagaRunner.class);

    public record Progress(String actionId, String orderNo, String refundNo, RefundSaga.Phase phase,
                           String evidence, int attempts, boolean manualReview, String lastError) {}

    private final RefundSagaStore store;
    private final RefundPayment payment;
    private final RefundApplicationService refunds;
    private final boolean enabled;
    private final int maxAttempts;
    private final long retryDelayMs;

    public RefundSagaRunner(RefundSagaStore store, RefundPayment payment, RefundApplicationService refunds,
                            @Value("${ddd.refund.worker-enabled:false}") boolean enabled,
                            @Value("${ddd.refund.max-attempts:3}") int maxAttempts,
                            @Value("${ddd.refund.retry-delay-ms:3000}") long retryDelayMs) {
        if (maxAttempts <= 0 || retryDelayMs <= 0) throw new IllegalArgumentException("退款重试参数须为正数");
        this.store = store;
        this.payment = payment;
        this.refunds = refunds;
        this.enabled = enabled;
        this.maxAttempts = maxAttempts;
        this.retryDelayMs = retryDelayMs;
    }

    @Scheduled(fixedDelayString = "${ddd.refund.sweep-ms:1000}")
    public void sweep() {
        if (enabled) store.due(maxAttempts).forEach(this::advance);
    }

    public Progress start(PartialRefundCommand command) {
        return view(refunds.startSaga(command));
    }

    public Optional<Progress> find(String orderNo, String refundNo) {
        return store.find(orderNo, refundNo).map(this::view);
    }

    public Optional<Progress> resume(String orderNo, String refundNo) {
        return store.find(orderNo, refundNo).map(saga -> {
            if (!saga.finished()) store.resume(saga, maxAttempts);
            return find(orderNo, refundNo).orElseThrow();
        });
    }

    private Progress view(RefundSaga saga) {
        return new Progress(saga.actionId(), saga.orderNo(), saga.refundNo(), saga.phase(), saga.evidence(),
                saga.attempts(), !saga.finished() && saga.attempts() >= maxAttempts, saga.lastError());
    }

    private void advance(RefundSaga due) {
        if (!store.claim(due, maxAttempts, retryDelayMs)) return;
        var claimed = new RefundSaga(due.actionId(), due.orderNo(), due.refundNo(), due.paymentNo(),
                due.amountMinor(), due.phase(), due.evidence(), due.attempts() + 1, due.lastError(), due.version() + 1);
        try {
            if (claimed.phase() == RefundSaga.Phase.WAITING_PAYMENT) {
                acceptPaymentResult(claimed, payment.advance(claimed));
            } else {
                refunds.finishSaga(claimed);
            }
        } catch (RuntimeException failed) {
            store.retry(claimed, "STEP_FAILED", null);
            LOG.warn("Refund action {} remains in {} ({})", claimed.actionId(), claimed.phase(),
                    failed.getClass().getSimpleName());
        }
    }

    private void acceptPaymentResult(RefundSaga saga, RefundPayment.Result result) {
        if (result == null || !result.matches(saga) || result.outcome() == null
                || result.outcome() == RefundPayment.Outcome.REVIEW) {
            store.retry(saga, "PAYMENT_RESULT_REVIEW", maxAttempts);
            return;
        }
        if (result.outcome() == RefundPayment.Outcome.PENDING) {
            store.retry(saga, "PAYMENT_RESULT_UNKNOWN", null);
            return;
        }
        if (result.evidence() == null || result.evidence().isBlank() || result.evidence().length() > 128) {
            store.retry(saga, "PAYMENT_EVIDENCE_INVALID", maxAttempts);
            return;
        }
        var next = result.outcome() == RefundPayment.Outcome.SUCCEEDED
                ? RefundSaga.Phase.RECORD_SUCCESS : RefundSaga.Phase.RELEASE_QUOTA;
        store.move(saga, next, result.evidence());
    }
}
