package com.worknai.mobilepay.modules.admin.api;

import com.worknai.mobilepay.modules.admin.application.StaffPrincipal;
import com.worknai.mobilepay.modules.admin.persistence.AdminPage;
import com.worknai.mobilepay.modules.admin.persistence.AdminPayments;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin")
class AdminPaymentsController {
    private final AdminPayments payments;
    private final AuditLog audit;

    AdminPaymentsController(AdminPayments payments, AuditLog audit) {
        this.payments = payments;
        this.audit = audit;
    }

    @GetMapping("/payments")
    AdminPage<AdminPayments.PaymentRow> payments(@AuthenticationPrincipal StaffPrincipal actor,
                                                @Valid @ModelAttribute PaymentSearch search,
                                                @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
                                                @RequestParam(required = false) @Size(max = 128) String cursor) {
        var result = payments.payments(search.filter(), false, cursor, limit);
        audit.recordStaff(actor.id(), search.ownerId(), "PAYMENTS_VIEWED");
        return result;
    }

    @GetMapping("/refunds")
    AdminPage<AdminPayments.PaymentRow> refunds(@AuthenticationPrincipal StaffPrincipal actor,
                                               @Valid @ModelAttribute PaymentSearch search,
                                               @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
                                               @RequestParam(required = false) @Size(max = 128) String cursor) {
        var result = payments.payments(search.filter(), true, cursor, limit);
        audit.recordStaff(actor.id(), search.ownerId(), "REFUNDS_VIEWED");
        return result;
    }

    @GetMapping("/payments/{id}")
    AdminPayments.PaymentDetail payment(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID id) {
        var result = payments.payment(id);
        audit.recordStaff(actor.id(), id, "PAYMENT_VIEWED");
        return result;
    }

    @GetMapping("/payments/{id}/ledger")
    List<AdminPayments.Journal> ledger(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID id) {
        var result = payments.journal(id);
        audit.recordStaff(actor.id(), id, "PAYMENT_LEDGER_VIEWED");
        return result;
    }

    record PaymentSearch(UUID ownerId, PaymentStatus status, ServiceKind kind,
                         @Pattern(regexp = "[A-Za-z0-9_-]{1,128}") String reference) {
        AdminPayments.Filter filter() {
            return new AdminPayments.Filter(ownerId, status, kind, reference);
        }
    }
}
