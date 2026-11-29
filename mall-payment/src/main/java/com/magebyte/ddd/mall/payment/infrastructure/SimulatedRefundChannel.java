package com.magebyte.ddd.mall.payment.infrastructure;

import com.magebyte.ddd.mall.payment.domain.RefundChannel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import java.net.http.HttpClient;
import java.time.Duration;

@Component
public class SimulatedRefundChannel implements RefundChannel {
    public record Report(Request request, String status, String reference, boolean finalNoRefund) {}

    private final RestClient client;

    public SimulatedRefundChannel(@Value("${ddd.refund.channel-base-url:}") String baseUrl,
                                  @Value("${ddd.refund.channel-timeout-ms:650}") long timeoutMs) {
        var timeout = Duration.ofMillis(timeoutMs);
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(timeout).build());
        factory.setReadTimeout(timeout);
        client = baseUrl.isBlank() ? null : RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public Result refund(Request request) {
        return exchange(request, true);
    }

    @Override
    public Result query(Request request) {
        return exchange(request, false);
    }

    private Result exchange(Request request, boolean send) {
        if (client == null) return new Result(Outcome.UNKNOWN, null);
        Report report;
        try {
            var call = send
                    ? client.post().uri("/refunds/{actionId}", request.actionId()).body(request)
                    : client.get().uri("/refunds/{actionId}?paymentNo={paymentNo}&channelTxnNo={txn}&amountMinor={amount}&currency={currency}",
                            request.actionId(), request.paymentNo(), request.channelTxnNo(), request.amountMinor(), request.currency());
            report = call.retrieve().body(Report.class);
        } catch (RestClientException unavailable) {
            return new Result(Outcome.UNKNOWN, null);
        }
        if (report == null || !request.equals(report.request()) || report.status() == null) {
            return new Result(Outcome.REVIEW, null);
        }
        return switch (report.status()) {
            case "NOT_FOUND" -> send ? new Result(Outcome.UNKNOWN, null) : new Result(Outcome.NOT_FOUND, null);
            case "PROCESSING" -> new Result(Outcome.UNKNOWN, null);
            case "REFUNDED" -> terminal(Outcome.SUCCEEDED, report.reference());
            case "DECLINED" -> report.finalNoRefund()
                    ? terminal(Outcome.REJECTED, report.reference()) : new Result(Outcome.UNKNOWN, null);
            default -> new Result(Outcome.REVIEW, null);
        };
    }

    private static Result terminal(Outcome outcome, String reference) {
        return reference == null || reference.isBlank() || reference.length() > 128
                ? new Result(Outcome.REVIEW, null) : new Result(outcome, reference);
    }
}
