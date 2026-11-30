package com.worknai.mobilepay.modules.payments.domain;

import java.util.UUID;
import tools.jackson.databind.JsonNode;

public interface PaymentGateway {
    JsonNode createOrder(Payment payment);
    JsonNode order(UUID payment);
    JsonNode paymentsForOrder(String orderId);
    JsonNode payment(String orderId, String paymentId);
    JsonNode refundsForOrder(String orderId);
    JsonNode createRefund(String orderId, UUID payment, long amountMinor);
    JsonNode refund(String orderId, String refundId);
}
