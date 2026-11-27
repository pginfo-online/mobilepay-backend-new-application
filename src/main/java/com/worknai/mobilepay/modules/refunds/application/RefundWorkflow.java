package com.worknai.mobilepay.modules.refunds.application;

import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentGateway;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

@Service
public class RefundWorkflow {
    private final PaymentGateway gateway;

    public RefundWorkflow(PaymentGateway gateway) {
        this.gateway = gateway;
    }

    public Result verifyOrCreate(Payment payment) {
        JsonNode response = payment.refundId() == null
                ? gateway.createRefund(payment.captureId(), payment.id(), payment.amountMinor())
                : gateway.refund(payment.captureId(), payment.refundId());
        String id = response.path("id").asString("");
        String status = response.path("status").asString("");
        var amount = response.path("amount");
        if (!id.matches("rfnd_[A-Za-z0-9]{1,70}") || !"refund".equals(response.path("entity").asString())
                || !payment.captureId().equals(response.path("payment_id").asString())
                || payment.refundId() != null && !payment.refundId().equals(id)
                || !payment.id().toString().equals(response.path("receipt").asString())
                || !"INR".equals(response.path("currency").asString())
                || !amount.isIntegralNumber() || !amount.canConvertToLong() || amount.longValue() != payment.amountMinor()) {
            throw ProviderHttp.invalidResponse();
        }
        return switch (status) {
            case "processed" -> new Result(id, true, false);
            case "pending" -> new Result(id, false, false);
            case "failed" -> new Result(id, false, true);
            default -> throw ProviderHttp.invalidResponse();
        };
    }

    public record Result(String id, boolean processed, boolean failed) {}
}
