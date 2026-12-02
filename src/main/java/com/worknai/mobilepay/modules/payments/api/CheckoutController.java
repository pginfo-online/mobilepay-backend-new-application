package com.worknai.mobilepay.modules.payments.api;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.modules.payments.application.PaymentSignals;
import com.worknai.mobilepay.modules.payments.application.PaymentVerification;
import com.worknai.mobilepay.modules.payments.domain.PaymentGateway;
import com.worknai.mobilepay.modules.payments.domain.PaymentView;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/checkout")
class CheckoutController {
    private final PaymentStore store;
    private final PaymentSignals signals;
    private final MobilePayProperties properties;
    private final Clock clock;
    private final PaymentGateway gateway;
    private final RateLimits limits;

    CheckoutController(PaymentStore store, PaymentSignals signals, MobilePayProperties properties, Clock clock,
                       PaymentGateway gateway, RateLimits limits) {
        this.gateway = gateway;
        this.store = store;
        this.signals = signals;
        this.properties = properties;
        this.clock = clock;
        this.limits = limits;
    }

    @GetMapping("/{id}/session")
    Map<String, String> session(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable UUID id,
                                HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!properties.moneyEnabled()) throw ApiException.unavailable("CHECKOUT_UNAVAILABLE");
        var payment = store.owned(customer.id(), id).orElseThrow(ApiException::missing);
        if (!id.toString().equals(PaymentView.of(payment, clock.instant()).checkoutOrderId())) {
            throw ApiException.conflict("CHECKOUT_CLOSED");
        }
        limits.count("checkout-session", customer.id().toString(), 20, 60_000);
        JsonNode order;
        try {
            order = gateway.order(id);
            PaymentVerification.order(order, payment);
        } catch (ProviderFailure failure) {
            throw failure.onRead();
        }
        String session = order.path("payment_session_id").asString("");
        if (!"ACTIVE".equals(order.path("order_status").asString()) || session.isBlank()) {
            throw ApiException.conflict("CHECKOUT_CLOSED");
        }
        return Map.of("orderId", payment.orderId(), "paymentSessionId", session, "environment", properties.cashfree().environment());
    }

    @PostMapping("/{id}/confirm")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PaymentView confirm(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable UUID id) {
        if (!properties.moneyEnabled()) {
            throw ApiException.unavailable("CHECKOUT_UNAVAILABLE");
        }
        var payment = store.owned(customer.id(), id).orElseThrow(ApiException::missing);
        if (payment.orderId() == null) {
            throw ApiException.conflict("ORDER_NOT_READY");
        }
        signals.captureHint(id);
        return PaymentView.of(payment, clock.instant());
    }
}
