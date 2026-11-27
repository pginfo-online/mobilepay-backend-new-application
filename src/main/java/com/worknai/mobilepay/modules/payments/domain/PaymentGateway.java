package com.worknai.mobilepay.modules.payments.domain;

import java.util.UUID;
import tools.jackson.databind.JsonNode;

public interface PaymentGateway {
    JsonNode createOrder(UUID payment, long amountMinor);
    JsonNode ordersByReceipt(UUID payment);
    JsonNode paymentsForOrder(String orderId);
    JsonNode payment(String paymentId);
    JsonNode createRefund(String captureId, UUID payment, long amountMinor);
    JsonNode refund(String captureId, String refundId);
}
