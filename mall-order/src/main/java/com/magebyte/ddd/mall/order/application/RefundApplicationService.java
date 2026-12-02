package com.magebyte.ddd.mall.order.application;

import com.magebyte.ddd.mall.order.domain.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.time.Instant;
import java.time.ZoneId;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.UUID;
import java.math.BigDecimal;

/** 把额度、申请和订单侧流程进度提交到同一个本地事务。 */
@Service
public class RefundApplicationService {
    private static final int MAX_ATTEMPTS = 3;
    private final OrderRepository orders;
    private final RefundSagaStore sagas;
    private final PartialRefundCompletionOutbox completionOutbox;
    private final TransactionTemplate attemptTransaction;

    public RefundApplicationService(OrderRepository orders, RefundSagaStore sagas,
                                    PartialRefundCompletionOutbox completionOutbox,
                                    PlatformTransactionManager transactionManager) {
        this.orders = orders;
        this.sagas = sagas;
        this.completionOutbox = completionOutbox;
        this.attemptTransaction = new TransactionTemplate(transactionManager);
        this.attemptTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional
    public Refund requestFullRefund(FullRefundCommand command) {
        Order order = find(command.orderNo());
        order.requestFullRefund(command.refundNo(), command.amount(), command.reason(),
                command.operatedBy(), LocalDateTime.now());
        return orders.save(order).refund();
    }

    @Transactional
    public Refund recordResult(String orderNo, RefundResult result, String operatedBy) {
        Order order = find(orderNo);
        order.recordRefundResult(result, operatedBy, LocalDateTime.now());
        return orders.save(order).refund();
    }

    public PartialRefund requestPartialRefund(PartialRefundCommand command) {
        return updatePartialRefund(command.orderNo(), command.refundNo(), order ->
                order.requestPartialRefund(command.refundNo(), command.lineId(), command.quantity(),
                        command.reason(), LocalDateTime.now()));
    }

    public PartialRefund recordPartialResult(String orderNo, RefundResult result) {
        return updatePartialRefund(orderNo, result.refundNo(), order -> {
            if (sagas.find(orderNo, result.refundNo()).isPresent()) {
                throw new OrderDomainException("流程管理的退款须由 Saga 回记");
            }
            return order.recordPartialRefundResult(result, LocalDateTime.now());
        });
    }

    private PartialRefund updatePartialRefund(String orderNo, String refundNo, Predicate<Order> change) {
        return inOrderTransaction(() -> {
            Order order = find(orderNo);
            return (change.test(order) ? orders.save(order) : order).partialRefund(refundNo);
        });
    }

    public RefundSaga startSaga(PartialRefundCommand command) {
        return inOrderTransaction(() -> {
            Order order = find(command.orderNo());
            boolean created = order.requestPartialRefund(command.refundNo(), command.lineId(), command.quantity(),
                    command.reason(), LocalDateTime.now());
            if (!created) {
                return sagas.find(command.orderNo(), command.refundNo())
                        .orElseThrow(() -> new OrderDomainException("存量退款申请不自动发往渠道"));
            }
            String paymentNo = sagas.acceptedPaymentNo(command.orderNo())
                    .orElseThrow(() -> new OrderDomainException("缺少订单已接受的原支付单"));
            var refund = orders.save(order).partialRefund(command.refundNo());
            var saga = new RefundSaga(UUID.randomUUID().toString(), command.orderNo(), command.refundNo(), paymentNo,
                    refund.amount().amount().movePointRight(2).longValueExact(),
                    RefundSaga.Phase.WAITING_PAYMENT, null, 0, null, 0);
            sagas.insert(saga);
            return saga;
        });
    }

    void finishSaga(RefundSaga saga) {
        inOrderTransaction(() -> {
            boolean succeeded = saga.phase() == RefundSaga.Phase.RECORD_SUCCESS;
            if (!sagas.move(saga, succeeded ? RefundSaga.Phase.SUCCEEDED : RefundSaga.Phase.REJECTED,
                    saga.evidence())) return null;

            var result = new RefundResult(saga.refundNo(), Money.of(BigDecimal.valueOf(saga.amountMinor(), 2)),
                    succeeded ? RefundResult.Outcome.SUCCEEDED : RefundResult.Outcome.REJECTED, saga.evidence());
            Order order = find(saga.orderNo());
            Instant recordedAt = Instant.now();
            if (order.recordPartialRefundResult(result, LocalDateTime.ofInstant(recordedAt, ZoneId.systemDefault()))) {
                Order saved = orders.save(order);
                if (succeeded) completionOutbox.append(saved.orderNo(), saved.partialRefund(saga.refundNo()), recordedAt);
            }
            return null;
        });
    }

    private <T> T inOrderTransaction(Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return attemptTransaction.execute(transaction -> work.get());
            } catch (OrderVersionConflictException conflict) {
                if (attempt == MAX_ATTEMPTS) {
                    throw conflict;
                }
            }
        }
    }

    private Order find(String orderNo) {
        return orders.findByOrderNo(orderNo).orElseThrow(() -> new OrderNotFoundException(orderNo));
    }
}
