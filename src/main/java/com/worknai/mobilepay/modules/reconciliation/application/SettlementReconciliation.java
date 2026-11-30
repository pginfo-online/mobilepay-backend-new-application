package com.worknai.mobilepay.modules.reconciliation.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Objects;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SettlementReconciliation {
    public enum Source { GATEWAY, PROVIDER, BANK }
    public enum Status { CAPTURED, DEBITED, REFUNDED, SETTLED }
    public enum Match { MATCHED, LOCAL_PAYMENT_MISSING, AMOUNT_MISMATCH, REFERENCE_MISMATCH, LEDGER_ENTRY_MISSING, DUPLICATE }

    private final JdbcTemplate jdbc;
    private final PaymentStore payments;
    private final ReconciliationIssues issues;
    private final AuditLog audit;
    private final Clock clock;

    public SettlementReconciliation(JdbcTemplate jdbc, PaymentStore payments, ReconciliationIssues issues, AuditLog audit,
                                    Clock clock) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.issues = issues;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional
    public Match ingest(UUID actor, Evidence evidence) {
        validate(evidence);
        jdbc.queryForList("SELECT id FROM payment WHERE id = ? FOR UPDATE", UUID.class, evidence.paymentId());
        int insert = jdbc.update("""
                INSERT INTO settlement_evidence (source, evidence_id, payment_id, status,
                    external_reference, amount_minor, occurred_at)
                VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (source, evidence_id) DO NOTHING
                """, evidence.source().name(), evidence.evidenceId(), evidence.paymentId(), evidence.status().name(),
                evidence.externalReference(), evidence.amountMinor(), Timestamp.from(evidence.occurredAt()));
        if (insert == 0) {
            boolean same = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT (payment_id, status, external_reference, amount_minor, occurred_at) = (?, ?, ?, ?, ?)
                    FROM settlement_evidence WHERE source = ? AND evidence_id = ?
                    """, Boolean.class, evidence.paymentId(), evidence.status().name(), evidence.externalReference(),
                    evidence.amountMinor(), Timestamp.from(evidence.occurredAt()), evidence.source().name(), evidence.evidenceId()));
            if (!same) {
                throw ApiException.conflict("EVIDENCE_ID_REUSED");
            }
        } else {
            audit.recordStaff(actor, evidence.paymentId(), "SETTLEMENT_EVIDENCE_IMPORTED");
        }
        var local = payments.byId(evidence.paymentId());
        if (local.isEmpty()) {
            return Match.LOCAL_PAYMENT_MISSING;
        }
        var payment = local.get();
        var expected = expected(payment, evidence.source(), evidence.status());
        Match result;
        if (!Objects.equals(evidence.externalReference(), expected.reference())) {
            result = Match.REFERENCE_MISMATCH;
        } else if (expected.amountMinor() == null || evidence.amountMinor() != expected.amountMinor()) {
            result = Match.AMOUNT_MISMATCH;
        } else if (!ledgerContains(payment.id(), expected)) {
            result = Match.LEDGER_ENTRY_MISSING;
        } else {
            long count = jdbc.queryForObject("""
                    SELECT count(*) FROM settlement_evidence WHERE payment_id = ? AND source = ? AND status = ?
                      AND external_reference = ? AND amount_minor = ?
                    """, Long.class, payment.id(), evidence.source().name(), evidence.status().name(),
                    expected.reference(), expected.amountMinor());
            result = count > 1 ? Match.DUPLICATE : Match.MATCHED;
        }
        if (result != Match.MATCHED) {
            issues.open(payment.id(), "SETTLEMENT_" + evidence.source() + "_" + result);
        }
        return result;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Coverage coverage(UUID paymentId) {
        var payment = payments.byId(paymentId).orElseThrow(ApiException::missing);
        List<String> missing = new ArrayList<>();
        if (payment.captureId() != null) {
            checkEvidence(payment, Source.GATEWAY, Status.CAPTURED, missing);
            checkEvidence(payment, Source.BANK, Status.SETTLED, missing);
        }
        if (payment.providerDebitMinor() != null) {
            checkEvidence(payment, Source.PROVIDER, Status.DEBITED, missing);
            boolean reversed = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM ledger_journal WHERE payment_id = ? AND event_type = 'PROVIDER_REVERSAL')
                    """, Boolean.class, paymentId));
            if (reversed) {
                checkEvidence(payment, Source.PROVIDER, Status.REFUNDED, missing);
            }
        }
        if (payment.refundId() != null && payment.status() == PaymentStatus.REFUNDED) {
            checkEvidence(payment, Source.GATEWAY, Status.REFUNDED, missing);
        }
        return new Coverage(payment.status().name(), List.copyOf(missing));
    }

    private void checkEvidence(Payment payment, Source source, Status status, List<String> missing) {
        var expected = expected(payment, source, status);
        boolean found = expected.reference() != null && expected.amountMinor() != null
                && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM settlement_evidence WHERE payment_id = ? AND source = ? AND status = ?
                      AND external_reference = ? AND amount_minor = ?
                )
                """, Boolean.class, payment.id(), source.name(), status.name(), expected.reference(), expected.amountMinor()))
                && ledgerContains(payment.id(), expected);
        if (!found) {
            missing.add(source.name() + "_" + status.name());
        }
    }

    private boolean ledgerContains(UUID paymentId, Expected expected) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ledger_journal WHERE payment_id = ? AND event_type = ? AND amount_minor = ?)
                """, Boolean.class, paymentId, expected.event(), expected.amountMinor()));
    }

    private Expected expected(Payment payment, Source source, Status status) {
        String event = switch (status) {
            case CAPTURED, SETTLED -> "CAPTURE";
            case DEBITED -> "PROVIDER_DEBIT";
            case REFUNDED -> source == Source.PROVIDER ? "PROVIDER_REVERSAL" : "CUSTOMER_REFUND";
        };
        String reference = switch (source) {
            case BANK -> payment.captureId();
            case GATEWAY -> status == Status.REFUNDED ? payment.refundId() : payment.captureId();
            case PROVIDER -> payment.providerReference();
        };
        Long amount = source == Source.PROVIDER ? payment.providerDebitMinor() : Long.valueOf(payment.amountMinor());
        return new Expected(event, reference, amount);
    }

    private record Expected(String event, String reference, Long amountMinor) {}

    public record Coverage(String paymentStatus, List<String> missingEvidence) {}

    private void validate(Evidence evidence) {
        boolean valid = switch (evidence.source()) {
            case GATEWAY -> evidence.status() == Status.CAPTURED || evidence.status() == Status.REFUNDED;
            case PROVIDER -> evidence.status() == Status.DEBITED || evidence.status() == Status.REFUNDED;
            case BANK -> evidence.status() == Status.SETTLED;
        };
        if (!valid || evidence.occurredAt().isBefore(Instant.EPOCH)
                || evidence.occurredAt().isAfter(clock.instant().plusSeconds(300))) {
            throw ApiException.invalid("INVALID_SETTLEMENT_EVIDENCE");
        }
    }

    public record Evidence(Source source, String evidenceId, UUID paymentId, Status status, String externalReference,
                           long amountMinor, Instant occurredAt) {}
}
