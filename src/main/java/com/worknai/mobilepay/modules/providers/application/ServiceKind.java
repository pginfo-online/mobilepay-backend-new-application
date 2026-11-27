package com.worknai.mobilepay.modules.providers.application;

public enum ServiceKind {
    PREPAID, DTH, BBPS;

    public boolean isBill() {
        return this == BBPS;
    }
}
