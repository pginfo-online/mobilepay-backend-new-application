package com.worknai.mobilepay.modules.reconciliation.api;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.admin.persistence.AdminReconciliation;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.payments.application.PaymentSignals;
import com.worknai.mobilepay.modules.reconciliation.application.SettlementReconciliation;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/reconciliation")
class ReconciliationController {
    private final AdminReconciliation queries;
    private final AuditLog audit;
    private final PaymentSignals signals;
    private final SettlementReconciliation settlements;

    ReconciliationController(AdminReconciliation queries, AuditLog audit, PaymentSignals signals,
                             SettlementReconciliation settlements) {
        this.queries = queries;
        this.audit = audit;
        this.signals = signals;
        this.settlements = settlements;
    }

    @GetMapping("/issues")
    List<AdminReconciliation.Issue> issues(@AuthenticationPrincipal StaffPrincipal actor,
                                           @RequestParam(required = false) UUID paymentId,
                                           @RequestParam(required = false) Instant afterSeen,
                                           @RequestParam(required = false) UUID afterPaymentId,
                                           @RequestParam(required = false) @Pattern(regexp = "[A-Z0-9_]{1,64}") String afterCode,
                                           @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        var result = queries.issues(paymentId, afterSeen, afterPaymentId, afterCode, limit);
        audit.recordStaff(actor.id(), paymentId, "RECONCILIATION_ISSUES_VIEWED");
        return result;
    }

    @GetMapping("/evidence")
    AdminReconciliation.EvidencePage evidence(@AuthenticationPrincipal StaffPrincipal actor, @RequestParam UUID paymentId,
                                               @RequestParam(required = false) @Size(max = 140) String cursor,
                                               @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        var result = queries.evidence(paymentId, cursor, limit);
        audit.recordStaff(actor.id(), paymentId, "SETTLEMENT_EVIDENCE_VIEWED");
        return result;
    }

    @PostMapping("/{paymentId}/replay-read")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void replay(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID paymentId) {
        signals.replayRead(actor.id(), paymentId);
    }

    @GetMapping("/{paymentId}/coverage")
    SettlementReconciliation.Coverage coverage(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID paymentId) {
        var result = settlements.coverage(paymentId);
        audit.recordStaff(actor.id(), paymentId, "SETTLEMENT_COVERAGE_VIEWED");
        return result;
    }

    @PostMapping("/evidence")
    Result evidence(@AuthenticationPrincipal StaffPrincipal actor, @RequestBody @Valid Import evidence) {
        var match = settlements.ingest(actor.id(), new SettlementReconciliation.Evidence(evidence.source(),
                evidence.evidenceId(), evidence.paymentId(), evidence.status(), evidence.externalReference(),
                evidence.amountMinor(), evidence.occurredAt()));
        return new Result(match);
    }

    record Import(@NotNull SettlementReconciliation.Source source,
                  @NotBlank @Pattern(regexp = Inputs.IDEMPOTENCY_KEY) String evidenceId,
                  @NotNull UUID paymentId, @NotNull SettlementReconciliation.Status status,
                  @NotBlank @Pattern(regexp = Inputs.IDENTIFIER) String externalReference,
                  @Positive long amountMinor, @NotNull Instant occurredAt) {}
    record Result(SettlementReconciliation.Match match) {}
}
