package com.worknai.mobilepay.modules.gifts.api;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.gifts.application.GiftService;
import com.worknai.mobilepay.modules.gifts.domain.GiftCategoryMeta;
import com.worknai.mobilepay.modules.gifts.domain.GiftView;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Validated
@RestController
@RequestMapping("/api/v1/gifts")
class GiftController {
    private final GiftService gifts;

    GiftController(GiftService gifts) {
        this.gifts = gifts;
    }

    @GetMapping("/categories")
    CategoriesResponse categories() {
        return new CategoriesResponse(gifts.categories());
    }

    @PostMapping
    GiftView create(@AuthenticationPrincipal CustomerPrincipal customer,
                    @RequestHeader("Idempotency-Key") @Pattern(regexp = Inputs.IDEMPOTENCY_KEY) String key,
                    @RequestBody @Valid CreateGiftInput input) {
        return gifts.create(customer.id(), key, new GiftService.CreateRequest(
                input.category(), input.recipientPhone(), input.recipientName(),
                input.occasion(), input.message(), input.payload()
        ));
    }

    @GetMapping("/sent")
    GiftService.GiftPage sent(@AuthenticationPrincipal CustomerPrincipal customer,
                              @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit,
                              @RequestParam(required = false) @Size(max = 128) String cursor) {
        return gifts.sent(customer.id(), cursor, limit);
    }

    @GetMapping("/received")
    GiftService.ReceivedPage received(@AuthenticationPrincipal CustomerPrincipal customer,
                                      @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit,
                                      @RequestParam(required = false) @Size(max = 128) String cursor) {
        return gifts.received(customer.id(), cursor, limit);
    }

    @GetMapping("/{idOrCode}")
    GiftView detail(@AuthenticationPrincipal CustomerPrincipal customer,
                    @PathVariable @Size(min = 6, max = 40) String idOrCode) {
        return gifts.get(customer.id(), idOrCode);
    }

    @PostMapping("/{code}/claim")
    GiftView claim(@AuthenticationPrincipal CustomerPrincipal customer,
                   @PathVariable @Size(min = 6, max = 24) String code,
                   @RequestHeader("Idempotency-Key") @Pattern(regexp = Inputs.IDEMPOTENCY_KEY) String key) {
        return gifts.claim(customer.id(), code, key);
    }

    @PostMapping("/{id}/cancel")
    GiftView cancel(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable UUID id) {
        return gifts.cancel(customer.id(), id);
    }

    @PostMapping("/{id}/remind")
    GiftView remind(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable UUID id) {
        return gifts.remind(customer.id(), id);
    }

    record CategoriesResponse(List<GiftCategoryMeta> categories) {}

    record CreateGiftInput(
            @NotBlank @Size(max = 32) String category,
            @NotBlank @Size(min = 10, max = 18) String recipientPhone,
            @NotBlank @Size(min = 1, max = 80) String recipientName,
            @Size(max = 40) String occasion,
            @Size(max = 240) String message,
            @NotNull JsonNode payload
    ) {}
}
