package com.magebyte.ddd.mall.order.interfaces.rest;

import com.magebyte.ddd.mall.commons.security.MessageAuthentication;
import com.magebyte.ddd.mall.order.application.PartialRefundCommand;
import com.magebyte.ddd.mall.order.application.RefundSagaRunner;
import com.magebyte.ddd.mall.order.domain.OrderDomainException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal/refund-sagas")
public class RefundSagaController {
    private final RefundSagaRunner sagas;
    private final String token;
    private final boolean startEnabled;

    public RefundSagaController(RefundSagaRunner sagas,
                                @Value("${ddd.refund.operations-token:}") String token,
                                @Value("${ddd.refund.start-enabled:false}") boolean startEnabled) {
        this.sagas = sagas;
        this.token = token;
        this.startEnabled = startEnabled;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public RefundSagaRunner.Progress start(@RequestHeader(name = "X-Refund-Operations-Token", required = false) String supplied,
                                           @RequestBody PartialRefundCommand command) {
        authorize(supplied);
        if (!startEnabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        try {
            return sagas.start(command);
        } catch (OrderDomainException invalid) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, invalid.getMessage(), invalid);
        }
    }

    @GetMapping
    public RefundSagaRunner.Progress status(@RequestHeader(name = "X-Refund-Operations-Token", required = false) String supplied,
                                            @RequestParam String orderNo, @RequestParam String refundNo) {
        authorize(supplied);
        return sagas.find(orderNo, refundNo)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @PostMapping("/resume")
    public RefundSagaRunner.Progress resume(@RequestHeader(name = "X-Refund-Operations-Token", required = false) String supplied,
                                            @RequestParam String orderNo, @RequestParam String refundNo) {
        authorize(supplied);
        return sagas.resume(orderNo, refundNo)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private void authorize(String supplied) {
        if (!MessageAuthentication.matches(token, supplied)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }
}
