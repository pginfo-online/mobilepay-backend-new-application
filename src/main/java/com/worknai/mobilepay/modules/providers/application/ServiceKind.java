package com.worknai.mobilepay.modules.providers.application;

public enum ServiceKind {
    PREPAID, DTH, BBPS, GIFT;

    public boolean isBill() {
        return this == BBPS;
    }

    public boolean isGift() {
        return this == GIFT;
    }
}
