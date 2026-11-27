package com.worknai.mobilepay.modules.payments.domain;

import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import java.time.Instant;
import java.util.UUID;

public record Payment(UUID id, UUID owner, ServiceKind kind, long amountMinor, PaymentStatus status,
                      String requestHash, byte[] encryptedTarget, Instant checkoutExpiresAt, String orderId,
                      String captureId, String providerReference, String networkReference, Long providerDebitMinor,
                      String refundId, String lastIssue, Instant createdAt, Instant updatedAt) {
    public String clientReference() {
        return id.toString();
    }

    public String encryptionContext() {
        return "payment:" + id;
    }
}
