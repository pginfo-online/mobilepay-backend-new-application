package com.worknai.mobilepay.modules.gifts.domain;

public enum GiftStatus {
    PAYMENT_PENDING,
    READY_TO_CLAIM,
    CLAIMED,
    FULFILLING,
    FULFILLED,
    FAILED,
    EXPIRED,
    CANCELLED,
    REFUND_PENDING,
    REFUNDED;

    public boolean terminal() {
        return this == FULFILLED || this == EXPIRED || this == CANCELLED || this == REFUNDED;
    }

    public boolean claimable() {
        return this == READY_TO_CLAIM;
    }
}
