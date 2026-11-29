package com.magebyte.ddd.mall.payment.interfaces;

import com.magebyte.ddd.mall.commons.security.MessageAuthentication;
import com.magebyte.ddd.mall.payment.application.PaymentRefundService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class RefundActionController {
    private final PaymentRefundService refunds;
    private final String token;

    public RefundActionController(PaymentRefundService refunds,
                                  @Value("${ddd.refund.handoff-token:}") String token) {
        this.refunds = refunds;
        this.token = token;
    }

    @PostMapping("/internal/refund-actions/advance")
    public PaymentRefundService.Reply advance(
            @RequestHeader(value = "X-Refund-Handoff-Token", required = false) String supplied,
            @RequestBody PaymentRefundService.Command command) {
        if (!MessageAuthentication.matches(token, supplied)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        try {
            return refunds.advance(command);
        } catch (IllegalArgumentException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, conflict.getMessage(), conflict);
        }
    }
}
