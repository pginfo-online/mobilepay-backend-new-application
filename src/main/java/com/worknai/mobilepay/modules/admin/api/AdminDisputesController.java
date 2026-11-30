package com.worknai.mobilepay.modules.admin.api;

import com.worknai.mobilepay.modules.admin.application.GatewayDisputes;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/disputes")
class AdminDisputesController {
    private final GatewayDisputes disputes;
    private final AuditLog audit;

    AdminDisputesController(GatewayDisputes disputes, AuditLog audit) {
        this.disputes = disputes;
        this.audit = audit;
    }

    @GetMapping
    GatewayDisputes.Page list(@AuthenticationPrincipal StaffPrincipal actor,
                              @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit,
                              @RequestParam(defaultValue = "0") @Min(0) @Max(1_000_000) int skip) {
        var page = disputes.list(limit, skip);
        audit.recordStaff(actor.id(), null, "GATEWAY_DISPUTES_VIEWED");
        return page;
    }

    @GetMapping("/{id}")
    GatewayDisputes.Dispute dispute(@AuthenticationPrincipal StaffPrincipal actor,
                                   @PathVariable @Pattern(regexp = GatewayDisputes.DISPUTE_ID) String id) {
        var dispute = disputes.get(id);
        audit.recordStaff(actor.id(), dispute.paymentId(), "GATEWAY_DISPUTE_VIEWED");
        return dispute;
    }
}
