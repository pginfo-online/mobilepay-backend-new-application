package com.worknai.mobilepay.modules.payments.domain;

import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import java.time.Instant;
import java.util.UUID;

public record PaymentView(UUID id, ServiceKind service, PaymentStatus status, long amountMinor, String currency,
                          String checkoutOrderId, String providerReference, String networkReference,
                          Instant checkoutExpiresAt, Instant createdAt, Instant updatedAt) {
    public static PaymentView of(Payment payment, Instant now) {
        String checkout = payment.status() == PaymentStatus.PENDING_PAYMENT && payment.checkoutExpiresAt().isAfter(now)
                ? payment.orderId() : null;
        return new PaymentView(payment.id(), payment.kind(), payment.status(), payment.amountMinor(), "INR", checkout,
                payment.providerReference(), payment.networkReference(), payment.checkoutExpiresAt(),
                payment.createdAt(), payment.updatedAt());
    }
}
