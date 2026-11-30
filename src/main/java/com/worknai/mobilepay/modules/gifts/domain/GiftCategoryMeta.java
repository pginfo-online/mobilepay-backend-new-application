package com.worknai.mobilepay.modules.gifts.domain;

public record GiftCategoryMeta(
        String code,
        String displayName,
        String subtitle,
        String iconKey,
        boolean enabled,
        boolean comingSoon,
        int sortOrder,
        long minAmountMinor,
        long maxAmountMinor
) {}
