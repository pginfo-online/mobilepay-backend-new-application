package com.worknai.mobilepay.modules.payments.api;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.modules.payments.application.PaymentSignals;
import com.worknai.mobilepay.modules.payments.domain.PaymentView;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/checkout")
class CheckoutController {
    private final PaymentStore store;
    private final PaymentSignals signals;
    private final MobilePayProperties properties;
    private final Clock clock;

    CheckoutController(PaymentStore store, PaymentSignals signals, MobilePayProperties properties, Clock clock) {
        this.store = store;
        this.signals = signals;
        this.properties = properties;
        this.clock = clock;
    }

    @GetMapping("/config")
    Map<String, String> config() {
        if (!properties.moneyEnabled()) {
            throw ApiException.unavailable("CHECKOUT_UNAVAILABLE");
        }
        return Map.of("keyId", properties.razorpay().keyId(), "currency", "INR");
    }

    @PostMapping("/{id}/confirm")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PaymentView confirm(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable UUID id,
                        @RequestBody @Valid Confirmation confirmation) {
        if (!properties.moneyEnabled()) {
            throw ApiException.unavailable("CHECKOUT_UNAVAILABLE");
        }
        var payment = store.owned(customer.id(), id).orElseThrow(ApiException::missing);
        if (payment.orderId() == null) {
            throw ApiException.conflict("ORDER_NOT_READY");
        }
        String expected = Crypto.hmac(properties.razorpay().keySecret(),
                Crypto.utf8(payment.orderId() + "|" + confirmation.paymentId()));
        if (!Crypto.equalsSecret(expected, confirmation.signature())) {
            throw ApiException.invalid("INVALID_CHECKOUT_SIGNATURE");
        }
        signals.captureHint(id);
        return PaymentView.of(payment, clock.instant());
    }

    record Confirmation(@NotBlank @Pattern(regexp = "pay_[A-Za-z0-9]{1,70}") String paymentId,
                        @NotBlank @Pattern(regexp = "[a-f0-9]{64}") String signature) {}
}
