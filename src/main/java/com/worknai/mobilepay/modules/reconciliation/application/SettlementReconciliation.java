package com.worknai.mobilepay.modules.reconciliation.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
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

    public SettlementReconciliation(JdbcTemplate jdbc, PaymentStore payments, ReconciliationIssues issues, AuditLog audit) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.issues = issues;
        this.audit = audit;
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
            audit.record(actor, evidence.paymentId(), "SETTLEMENT_EVIDENCE_IMPORTED");
        }
        var local = payments.byId(evidence.paymentId());
        if (local.isEmpty()) {
            return Match.LOCAL_PAYMENT_MISSING;
        }
        var payment = local.get();
        String event = switch (evidence.status()) {
            case CAPTURED, SETTLED -> "CAPTURE";
            case DEBITED -> "PROVIDER_DEBIT";
            case REFUNDED -> evidence.source() == Source.PROVIDER ? "PROVIDER_REVERSAL" : "CUSTOMER_REFUND";
        };
        String ref = switch (evidence.source()) {
            case BANK -> payment.captureId();
            case GATEWAY -> evidence.status() == Status.REFUNDED ? payment.refundId() : payment.captureId();
            case PROVIDER -> payment.providerReference();
        };
        Long amount = evidence.source() == Source.PROVIDER ? payment.providerDebitMinor() : Long.valueOf(payment.amountMinor());
        Match result;
        if (!Objects.equals(evidence.externalReference(), ref)) {
            result = Match.REFERENCE_MISMATCH;
        } else if (amount == null || evidence.amountMinor() != amount) {
            result = Match.AMOUNT_MISMATCH;
        } else if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ledger_journal WHERE payment_id = ? AND event_type = ? AND amount_minor = ?)
                """, Boolean.class, payment.id(), event, amount))) {
            result = Match.LEDGER_ENTRY_MISSING;
        } else {
            int count = jdbc.queryForObject("""
                    SELECT count(*) FROM settlement_evidence WHERE payment_id = ? AND source = ? AND status = ?
                    """, Integer.class, payment.id(), evidence.source().name(), evidence.status().name());
            result = count > 1 ? Match.DUPLICATE : Match.MATCHED;
        }
        if (result != Match.MATCHED) {
            issues.open(payment.id(), "SETTLEMENT_" + evidence.source() + "_" + result);
        }
        return result;
    }

    public Coverage coverage(UUID paymentId) {
        var payment = payments.byId(paymentId).orElseThrow(ApiException::missing);
        List<String> missing = new ArrayList<>();
        if (payment.captureId() != null) {
            checkEvidence(paymentId, Source.GATEWAY, Status.CAPTURED, missing);
            checkEvidence(paymentId, Source.BANK, Status.SETTLED, missing);
        }
        if (payment.providerDebitMinor() != null) {
            checkEvidence(paymentId, Source.PROVIDER, Status.DEBITED, missing);
            boolean reversed = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM ledger_journal WHERE payment_id = ? AND event_type = 'PROVIDER_REVERSAL')
                    """, Boolean.class, paymentId));
            if (reversed) {
                checkEvidence(paymentId, Source.PROVIDER, Status.REFUNDED, missing);
            }
        }
        if (payment.refundId() != null && payment.status() == com.worknai.mobilepay.modules.payments.domain.PaymentStatus.REFUNDED) {
            checkEvidence(paymentId, Source.GATEWAY, Status.REFUNDED, missing);
        }
        return new Coverage(payment.status().name(), List.copyOf(missing));
    }

    private void checkEvidence(UUID paymentId, Source source, Status status, List<String> missing) {
        boolean found = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM settlement_evidence WHERE payment_id = ? AND source = ? AND status = ?)
                """, Boolean.class, paymentId, source.name(), status.name()));
        if (!found) {
            missing.add(source.name() + "_" + status.name());
        }
    }

    public record Coverage(String paymentStatus, List<String> missingEvidence) {}

    private void validate(Evidence evidence) {
        boolean valid = switch (evidence.source()) {
            case GATEWAY -> evidence.status() == Status.CAPTURED || evidence.status() == Status.REFUNDED;
            case PROVIDER -> evidence.status() == Status.DEBITED || evidence.status() == Status.REFUNDED;
            case BANK -> evidence.status() == Status.SETTLED;
        };
        if (!valid || evidence.occurredAt().isAfter(Instant.now().plusSeconds(300))) {
            throw ApiException.invalid("INVALID_SETTLEMENT_EVIDENCE");
        }
    }

    public record Evidence(Source source, String evidenceId, UUID paymentId, Status status, String externalReference,
                           long amountMinor, Instant occurredAt) {}
}
