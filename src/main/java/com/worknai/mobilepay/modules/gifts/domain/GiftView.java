package com.worknai.mobilepay.modules.gifts.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record GiftView(
        UUID id,
        String giftCode,
        String category,
        String senderName,
        String recipientName,
        String maskedRecipientPhone,
        String recipientPhone,
        String occasion,
        String message,
        long amountMinor,
        String currency,
        GiftStatus status,
        String paymentStatus,
        UUID paymentId,
        String checkoutOrderId,
        Instant checkoutExpiresAt,
        String shareUrl,
        Map<String, Object> summary,
        boolean isSender,
        boolean isRecipient,
        boolean canClaim,
        boolean canCancel,
        boolean canRemind,
        Instant expiresAt,
        Instant claimedAt,
        Instant fulfilledAt,
        Instant createdAt,
        Instant updatedAt
) {}
