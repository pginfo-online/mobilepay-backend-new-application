package com.worknai.mobilepay.modules.payments.application;

import com.worknai.mobilepay.modules.payments.infrastructure.PaymentWork.Stage;

record PaymentDecision(Stage stage, long delaySeconds, Effect effect, String reference, String network,
                       Long providerDebit, String issue) {
    enum Effect {
        NONE, ORDER_READY, CHECKOUT_EXPIRED, CHECKOUT_REJECTED, CAPTURED, CAPTURED_AFTER_EXPIRY, PROVIDER_REFERENCE, PROVIDER_PENDING, PROVIDER_UNKNOWN,
        FULFILLED, FAILED, REVERSED, REFUND_OPEN, REFUND_FINISHED
    }

    static PaymentDecision next(Stage stage, long delay) {
        return change(stage, delay, Effect.NONE, null);
    }

    static PaymentDecision change(Stage stage, long delay, Effect effect, String reference) {
        return new PaymentDecision(stage, delay, effect, reference, null, null, null);
    }

    static PaymentDecision issue(Stage stage, long delay, Effect effect, String code) {
        return new PaymentDecision(stage, delay, effect, null, null, null, code);
    }
}
