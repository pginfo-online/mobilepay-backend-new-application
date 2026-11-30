package com.worknai.mobilepay.modules.gifts.domain;

import java.time.Instant;
import java.util.UUID;

public record GiftOrder(
        UUID id,
        String giftCode,
        String category,
        UUID senderId,
        String senderName,
        String recipientPhone,
        String recipientName,
        String occasion,
        byte[] encryptedMessage,
        byte[] encryptedDetails,
        String summaryJson,
        long amountMinor,
        UUID paymentId,
        GiftStatus status,
        UUID claimedBy,
        Instant claimedAt,
        String claimIdempotencyKey,
        Instant expiresAt,
        Instant reminderSentAt,
        Instant fulfilledAt,
        String lastError,
        Instant createdAt,
        Instant updatedAt
) {
    public String encryptionContext() {
        return "gift:" + id;
    }
}
