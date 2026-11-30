package com.worknai.mobilepay.modules.gifts.domain;

import java.time.Instant;
import java.util.Map;

public record PublicGiftView(
        String giftCode,
        String category,
        String categoryName,
        String senderName,
        String recipientName,
        String maskedRecipientPhone,
        String occasion,
        String message,
        long amountMinor,
        String currency,
        GiftStatus status,
        Map<String, Object> summary,
        Instant expiresAt,
        Instant createdAt
) {}
