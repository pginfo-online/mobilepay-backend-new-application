package com.worknai.mobilepay.modules.transactions.api;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentView;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import com.worknai.mobilepay.security.CustomerPrincipal;
import com.worknai.mobilepay.modules.reporting.application.Receipts;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/transactions")
class TransactionController {
    private final PaymentStore store;
    private final Clock clock;
    private final Receipts receipts;

    TransactionController(PaymentStore store, Clock clock, Receipts receipts) {
        this.store = store;
        this.clock = clock;
        this.receipts = receipts;
    }

    @GetMapping("/{id}")
    PaymentView get(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable UUID id) {
        return PaymentView.of(store.owned(customer.id(), id).orElseThrow(ApiException::missing), clock.instant());
    }

    @GetMapping("/{id}/receipt")
    Receipts.Receipt receipt(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable UUID id) {
        return receipts.from(store.owned(customer.id(), id).orElseThrow(ApiException::missing));
    }

    @GetMapping
    History list(@AuthenticationPrincipal CustomerPrincipal customer, @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
                 @RequestParam(required = false) @Size(max = 128) String cursor) {
        Cursor after = Cursor.decode(cursor);
        var payments = store.history(customer.id(), after.createdAt(), after.id(), limit + 1);
        var next = payments.size() > limit ? Cursor.encode(payments.get(limit - 1)) : null;
        Instant now = clock.instant();
        return new History(payments.stream().limit(limit).map(payment -> PaymentView.of(payment, now)).toList(), next);
    }

    record History(List<PaymentView> transactions, String nextCursor) {}

    record Cursor(Instant createdAt, UUID id) {
        static Cursor decode(String value) {
            if (value == null) {
                return new Cursor(null, null);
            }
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(value), java.nio.charset.StandardCharsets.UTF_8)
                        .split("\\|", -1);
                if (parts.length == 2) {
                    return new Cursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
                }
            } catch (IllegalArgumentException | DateTimeException ignored) {
                // Invalid or expired client cursor.
            }
            throw ApiException.invalid("INVALID_CURSOR");
        }

        static String encode(Payment payment) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    Crypto.utf8(payment.createdAt() + "|" + payment.id()));
        }
    }
}
