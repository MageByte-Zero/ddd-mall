package com.magebyte.ddd.mall.refundsubscriber;

import com.magebyte.ddd.mall.commons.security.MessageAuthentication;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class RefundEventReplayController {
    private final RefundSubscriptionHandler handler;
    private final String replayToken;

    RefundEventReplayController(RefundSubscriptionHandler handler,
                                @Value("${ddd.refund.replay-token:}") String replayToken) {
        this.handler = handler;
        this.replayToken = replayToken;
    }

    @PostMapping("/internal/refund-events/replay")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void replay(@RequestHeader(name = "X-Refund-Replay-Token", required = false) String token,
                @RequestHeader(name = "X-Event-Id") String eventId, @RequestBody String payload) {
        if (!MessageAuthentication.matches(replayToken, token)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        try {
            handler.record(eventId, payload);
        } catch (RefundSubscriptionHandler.Conflict conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, conflict.getMessage(), conflict);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, invalid.getMessage(), invalid);
        }
    }
}
