package com.worknai.mobilepay.modules.billpayments.api;

import static com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient.BBPS;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.billpayments.application.BillPayments;
import com.worknai.mobilepay.modules.payments.domain.PaymentView;
import com.worknai.mobilepay.modules.providers.application.ProviderCatalogue;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/bbps")
class BillController {
    private final ProviderCatalogue catalogue;
    private final BillPayments bills;
    private final Clock clock;

    BillController(ProviderCatalogue catalogue, BillPayments bills, Clock clock) {
        this.catalogue = catalogue;
        this.bills = bills;
        this.clock = clock;
    }

    @GetMapping("/categories")
    JsonNode categories() {
        return catalogue.cached(BBPS + "/categories", Map.of(), Duration.ofMinutes(10));
    }

    @GetMapping("/billers")
    JsonNode billers(@RequestParam @Pattern(regexp = Inputs.IDENTIFIER) String category,
                     @RequestParam(required = false) @Size(max = 80) String q,
                     @RequestParam(defaultValue = "1") @Min(1) @Max(10000) int page,
                     @RequestParam(defaultValue = "50") @Min(1) @Max(200) int perPage) {
        Map<String, Object> params = new HashMap<>(Map.of("category", category, "page", page, "per_page", perPage));
        if (q != null && !q.isBlank()) {
            params.put("q", q.strip());
            return catalogue.live(BBPS + "/billers", params);
        }
        return catalogue.cached(BBPS + "/billers", params, Duration.ofMinutes(10));
    }

    @GetMapping("/billers/{id}")
    JsonNode biller(@PathVariable @Pattern(regexp = Inputs.IDENTIFIER) String id) {
        return catalogue.cached(BBPS + "/biller/" + id, Map.of(), Duration.ofMinutes(10));
    }

    @PostMapping("/fetch")
    BillPayments.FetchedBill fetch(@AuthenticationPrincipal CustomerPrincipal customer, @RequestBody @Valid Fetch input) {
        return bills.fetch(customer.id(), input.billerId(), input.mobileNumber(), input.customerParams().stream()
                .map(param -> new BillPayments.CustomerParam(param.paramName(), param.paramValue())).toList());
    }

    @PostMapping("/payments")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PaymentView create(@AuthenticationPrincipal CustomerPrincipal customer,
                       @RequestHeader("Idempotency-Key") @Pattern(regexp = Inputs.IDEMPOTENCY_KEY) String key,
                       @RequestBody @Valid BillOrder input) {
        return PaymentView.of(bills.create(customer.id(), key, input.contextId(), input.amountMinor()), clock.instant());
    }

    record Fetch(@NotBlank @Pattern(regexp = Inputs.IDENTIFIER) String billerId,
                 @NotBlank @Pattern(regexp = "[0-9]{10}") String mobileNumber,
                 @NotNull @Size(max = 15) List<@NotNull @Valid Param> customerParams) {}
    record Param(@NotBlank @Size(max = 100) String paramName, @NotBlank @Size(max = 200) String paramValue) {}
    record BillOrder(@NotNull UUID contextId, @Min(100) @Max(20_000_000) long amountMinor) {}
}
