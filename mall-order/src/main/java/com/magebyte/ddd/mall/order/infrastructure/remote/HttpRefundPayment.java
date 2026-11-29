package com.magebyte.ddd.mall.order.infrastructure.remote;

import com.magebyte.ddd.mall.order.domain.RefundPayment;
import com.magebyte.ddd.mall.order.domain.RefundSaga;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Component
public class HttpRefundPayment implements RefundPayment {
    private record Command(String actionId, String orderNo, String refundNo, String paymentNo, long amountMinor) {
        Command(RefundSaga saga) {
            this(saga.actionId(), saga.orderNo(), saga.refundNo(), saga.paymentNo(), saga.amountMinor());
        }

        Result withoutEvidence(Outcome outcome) {
            return new Result(actionId, orderNo, refundNo, paymentNo, amountMinor, outcome, null);
        }
    }

    private final RestClient client;
    private final String token;

    public HttpRefundPayment(@Value("${ddd.refund.payment-base-url:}") String baseUrl,
                             @Value("${ddd.refund.handoff-token:}") String token,
                             @Value("${ddd.refund.payment-timeout-ms:2500}") long timeoutMs) {
        var timeout = Duration.ofMillis(timeoutMs);
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(timeout).build());
        factory.setReadTimeout(timeout);
        this.client = baseUrl.isBlank() ? null : RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.token = token;
    }

    @Override
    public Result advance(RefundSaga saga) {
        var command = new Command(saga);
        if (client == null || token.isBlank()) return command.withoutEvidence(Outcome.PENDING);
        try {
            return client.post().uri("/internal/refund-actions/advance")
                    .header("X-Refund-Handoff-Token", token)
                    .body(command).retrieve().body(Result.class);
        } catch (RestClientResponseException response) {
            return command.withoutEvidence(response.getStatusCode().value() == 409 ? Outcome.REVIEW : Outcome.PENDING);
        } catch (RestClientException unavailable) {
            return command.withoutEvidence(Outcome.PENDING);
        }
    }
}
