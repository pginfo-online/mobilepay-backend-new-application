package com.worknai.mobilepay.modules.payments.application;

import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;

public interface GiftFulfillmentBridge {
    ServiceKind fulfillmentServiceKind(Payment payment);

    boolean isClaimedForFulfillment(Payment payment);

    void onPaymentFunded(Payment payment);

    void onPaymentStatusChanged(Payment payment, PaymentStatus status);
}
