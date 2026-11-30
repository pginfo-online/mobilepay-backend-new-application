package com.worknai.mobilepay.modules.refunds.application;

import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import com.worknai.mobilepay.modules.payments.application.PaymentVerification;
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
                ? gateway.createRefund(payment.orderId(), payment.id(), payment.amountMinor())
                : gateway.refund(payment.orderId(), payment.id().toString());
        String id = response.path("refund_id").asString("");
        String status = response.path("refund_status").asString("");
        if (!payment.id().toString().equals(id) || !payment.orderId().equals(response.path("order_id").asString())
                || !payment.captureId().equals(response.path("cf_payment_id").asString())
                || !"INR".equals(response.path("refund_currency").asString())
                || PaymentVerification.minor(response.path("refund_amount")) != payment.amountMinor()) {
            throw ProviderHttp.invalidResponse();
        }
        return switch (status) {
            case "SUCCESS" -> new Result(id, true, false);
            case "PENDING", "ONHOLD" -> new Result(id, false, false);
            case "FAILED", "CANCELLED" -> new Result(id, false, true);
            default -> throw ProviderHttp.invalidResponse();
        };
    }

    public record Result(String id, boolean processed, boolean failed) {}
}
