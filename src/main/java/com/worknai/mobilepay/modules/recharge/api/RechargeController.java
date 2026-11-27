package com.worknai.mobilepay.modules.recharge.api;

import static com.worknai.mobilepay.modules.providers.application.ServiceKind.PREPAID;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.payments.domain.PaymentView;
import com.worknai.mobilepay.modules.recharge.application.RechargeService;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/recharge")
class RechargeController {
    private final RechargeService recharge;
    private final Clock clock;

    RechargeController(RechargeService recharge, Clock clock) {
        this.recharge = recharge;
        this.clock = clock;
    }

    @GetMapping("/operators")
    JsonNode operators() {
        return recharge.operators(PREPAID);
    }

    @GetMapping("/operator")
    JsonNode operator(@RequestParam @Size(max = 16) String number) {
        return recharge.lookup(PREPAID, number);
    }

    @GetMapping("/plans")
    JsonNode plans(@RequestParam @Positive int operatorId,
                   @RequestParam(required = false) @Pattern(regexp = Inputs.IDENTIFIER) String circleCode,
                   @RequestParam(required = false) @Size(max = 16) String number) {
        return recharge.plans(PREPAID, operatorId, circleCode, number);
    }

    @GetMapping("/quote")
    RechargeService.Quote quote(@RequestParam @Positive int operatorId, @RequestParam @Min(100) @Max(5_000_000) long amountMinor) {
        return recharge.quote(PREPAID, operatorId, amountMinor);
    }

    @PostMapping("/payments")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PaymentView create(@AuthenticationPrincipal CustomerPrincipal customer,
                       @RequestHeader("Idempotency-Key") @Pattern(regexp = Inputs.IDEMPOTENCY_KEY) String key,
                       @RequestBody @Valid RechargeOrder input) {
        var payment = recharge.create(customer.id(), PREPAID, key, input.operatorId(), input.number(), input.amountMinor());
        return PaymentView.of(payment, clock.instant());
    }

    record RechargeOrder(@Positive int operatorId, @NotBlank @Size(max = 16) String number,
                         @Min(100) @Max(5_000_000) long amountMinor) {}
}
