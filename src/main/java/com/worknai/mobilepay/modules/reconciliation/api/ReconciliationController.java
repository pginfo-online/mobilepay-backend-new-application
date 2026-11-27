package com.worknai.mobilepay.modules.reconciliation.api;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.payments.application.PaymentSignals;
import com.worknai.mobilepay.modules.reconciliation.application.SettlementReconciliation;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/reconciliation")
class ReconciliationController {
    private final JdbcTemplate jdbc;
    private final PaymentSignals signals;
    private final SettlementReconciliation settlements;

    ReconciliationController(JdbcTemplate jdbc, PaymentSignals signals, SettlementReconciliation settlements) {
        this.jdbc = jdbc;
        this.signals = signals;
        this.settlements = settlements;
    }

    @GetMapping("/issues")
    List<Issue> issues(@RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return jdbc.query("""
                SELECT payment_id, code, first_seen_at, last_seen_at FROM reconciliation_issue
                WHERE resolved_at IS NULL ORDER BY first_seen_at, payment_id, code LIMIT ?
                """, (row, index) -> new Issue(row.getObject(1, UUID.class), row.getString(2),
                row.getTimestamp(3).toInstant(), row.getTimestamp(4).toInstant()), limit);
    }

    @PostMapping("/{paymentId}/replay-read")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void replay(@AuthenticationPrincipal CustomerPrincipal actor, @PathVariable UUID paymentId) {
        signals.replayRead(actor.id(), paymentId);
    }

    @GetMapping("/{paymentId}/coverage")
    SettlementReconciliation.Coverage coverage(@PathVariable UUID paymentId) {
        return settlements.coverage(paymentId);
    }

    @PostMapping("/evidence")
    Result evidence(@AuthenticationPrincipal CustomerPrincipal actor, @RequestBody @Valid Import evidence) {
        var match = settlements.ingest(actor.id(), new SettlementReconciliation.Evidence(evidence.source(),
                evidence.evidenceId(), evidence.paymentId(), evidence.status(), evidence.externalReference(),
                evidence.amountMinor(), evidence.occurredAt()));
        return new Result(match);
    }

    record Issue(UUID paymentId, String code, Instant firstSeenAt, Instant lastSeenAt) {}
    record Import(@NotNull SettlementReconciliation.Source source,
                  @NotBlank @Pattern(regexp = Inputs.IDEMPOTENCY_KEY) String evidenceId,
                  @NotNull UUID paymentId, @NotNull SettlementReconciliation.Status status,
                  @NotBlank @Pattern(regexp = Inputs.IDENTIFIER) String externalReference,
                  @Positive long amountMinor, @NotNull Instant occurredAt) {}
    record Result(SettlementReconciliation.Match match) {}
}
