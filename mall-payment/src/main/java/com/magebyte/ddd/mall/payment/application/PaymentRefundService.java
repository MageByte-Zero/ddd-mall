package com.magebyte.ddd.mall.payment.application;

import com.magebyte.ddd.mall.payment.domain.Payment;
import com.magebyte.ddd.mall.payment.domain.PaymentRepository;
import com.magebyte.ddd.mall.payment.domain.RefundAction;
import com.magebyte.ddd.mall.payment.domain.RefundActionStore;
import com.magebyte.ddd.mall.payment.domain.RefundChannel;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class PaymentRefundService {
    public record Command(String actionId, String orderNo, String refundNo, String paymentNo, long amountMinor) {}
    public enum Outcome { PENDING, SUCCEEDED, REJECTED, REVIEW }
    public record Reply(String actionId, String orderNo, String refundNo, String paymentNo, long amountMinor,
                        Outcome outcome, String evidence) {}

    private final PaymentRepository payments;
    private final RefundActionStore actions;
    private final RefundChannel channel;

    public PaymentRefundService(PaymentRepository payments, RefundActionStore actions, RefundChannel channel) {
        this.payments = payments;
        this.actions = actions;
        this.channel = channel;
    }

    public Reply advance(Command command) {
        validate(command);
        Payment payment = payments.find(command.paymentNo())
                .filter(p -> p.orderNo().equals(command.orderNo()) && p.confirmedAt() != null
                        && "CNY".equals(p.amount().currency()) && command.amountMinor() <= p.amount().minorUnits())
                .orElseThrow(() -> new IllegalArgumentException("原支付单未确认或身份、金额不匹配"));
        RefundAction requested = new RefundAction(command.actionId(), command.orderNo(), command.refundNo(),
                command.paymentNo(), command.amountMinor(), RefundAction.Phase.READY, null);
        RefundAction action = actions.register(requested);
        if (!action.actionId().equals(requested.actionId()) || !action.orderNo().equals(requested.orderNo())
                || !action.refundNo().equals(requested.refundNo()) || !action.paymentNo().equals(requested.paymentNo())
                || action.amountMinor() != requested.amountMinor()) {
            throw new IllegalArgumentException("原退款动作的身份或参数冲突");
        }
        if (action.terminal()) return saved(action);

        var request = new RefundChannel.Request(action.actionId(), action.paymentNo(), payment.channelTxnNo(),
                action.amountMinor(), payment.amount().currency());
        RefundChannel.Result result;
        // CHECKING 先提交，重启后才知道一次外部动作可能已经发生。
        if (actions.markChecking(action.actionId())) {
            result = channel.refund(request);
        } else {
            RefundAction current = actions.get(action.actionId());
            if (current.terminal()) return saved(current);
            result = channel.query(request);
            // 只有当前模拟协议承诺同动作同参去重，才能在未查到时按原身份重送。
            if (result.outcome() == RefundChannel.Outcome.NOT_FOUND) result = channel.refund(request);
        }

        return switch (result.outcome()) {
            case UNKNOWN, NOT_FOUND -> reply(action, Outcome.PENDING, null);
            case REVIEW -> reply(action, Outcome.REVIEW, null);
            case SUCCEEDED, REJECTED -> saveResult(action, result);
        };
    }

    private Reply saveResult(RefundAction action, RefundChannel.Result result) {
        var phase = RefundAction.Phase.valueOf(result.outcome().name());
        RefundAction recorded = actions.record(action.actionId(), phase, result.evidence());
        if (recorded.phase() != phase || !result.evidence().equals(recorded.evidence())) {
            return reply(action, Outcome.REVIEW, null);
        }
        return saved(recorded);
    }

    private static Reply saved(RefundAction action) {
        return reply(action, Outcome.valueOf(action.phase().name()), action.evidence());
    }

    private static Reply reply(RefundAction action, Outcome outcome, String evidence) {
        return new Reply(action.actionId(), action.orderNo(), action.refundNo(), action.paymentNo(),
                action.amountMinor(), outcome, evidence);
    }

    private static void validate(Command command) {
        if (command.actionId() == null || !UUID.fromString(command.actionId()).toString().equals(command.actionId())
                || invalid(command.orderNo(), 64) || invalid(command.refundNo(), 64)
                || invalid(command.paymentNo(), 48) || command.amountMinor() <= 0) {
            throw new IllegalArgumentException("退款动作参数不合法");
        }
    }

    private static boolean invalid(String value, int limit) {
        return value == null || value.isBlank() || value.length() > limit;
    }
}
