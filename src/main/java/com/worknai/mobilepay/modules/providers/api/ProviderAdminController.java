package com.worknai.mobilepay.modules.providers.api;

import static com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient.BBPS;
import static com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient.RECHARGE;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.providers.application.ProviderCatalogue;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/admin/provider")
class ProviderAdminController {
    private final ProviderCatalogue provider;
    private final AuditLog audit;

    ProviderAdminController(ProviderCatalogue provider, AuditLog audit) {
        this.provider = provider;
        this.audit = audit;
    }

    @GetMapping("/balance")
    JsonNode balance(@AuthenticationPrincipal StaffPrincipal admin, @RequestParam(required = false) ServiceKind service) {
        audit.recordStaff(admin.id(), null, "PROVIDER_BALANCE_ACCESSED");
        return provider.live((service == null ? "/ext/v1" : base(service)) + "/balance", Map.of());
    }

    @GetMapping("/transactions")
    JsonNode history(@AuthenticationPrincipal StaffPrincipal admin, @RequestParam ServiceKind service,
                     @RequestParam(defaultValue = "1") @Min(1) @Max(10000) int page,
                     @RequestParam(defaultValue = "20") @Min(1) @Max(100) int perPage,
                     @RequestParam(required = false) @Pattern(regexp = "PENDING|SUCCESS|FAILED|REFUNDED") String status,
                     @RequestParam(required = false) LocalDate from,
                     @RequestParam(required = false) LocalDate to) {
        if (from != null && to != null && to.isBefore(from)) {
            throw ApiException.invalid("INVALID_DATE_RANGE");
        }
        audit.recordStaff(admin.id(), null, "PROVIDER_HISTORY_ACCESSED");
        Map<String, Object> query = new HashMap<>(Map.of("page", page, "per_page", perPage));
        if (!service.isBill()) {
            query.put("service", service.name());
        }
        query.put("status", status);
        query.put("from_date", from);
        query.put("to_date", to);
        return provider.live(base(service) + "/transactions", query);
    }

    private String base(ServiceKind service) {
        return service.isBill() ? BBPS : RECHARGE;
    }
}
