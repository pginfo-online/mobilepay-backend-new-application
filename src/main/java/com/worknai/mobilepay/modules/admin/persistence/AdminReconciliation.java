package com.worknai.mobilepay.modules.admin.persistence;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.reconciliation.application.SettlementReconciliation.Source;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class AdminReconciliation {
    private final NamedParameterJdbcTemplate jdbc;

    AdminReconciliation(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, timeout = 5)
    public List<Issue> issues(UUID paymentId, Instant afterSeen, UUID afterPaymentId, String afterCode, int limit) {
        String sql = """
                SELECT payment_id, code, first_seen_at, last_seen_at FROM reconciliation_issue WHERE resolved_at IS NULL
                """;
        var params = new MapSqlParameterSource("limit", limit);
        if (paymentId != null) {
            sql += " AND payment_id = :payment";
            params.addValue("payment", paymentId);
        }
        if (afterSeen != null || afterPaymentId != null || afterCode != null) {
            if (afterSeen == null || afterPaymentId == null || afterCode == null || afterSeen.isBefore(Instant.EPOCH)
                    || !afterSeen.isBefore(Instant.parse("9999-01-01T00:00:00Z"))) {
                throw ApiException.invalid("INVALID_CURSOR");
            }
            sql += " AND (first_seen_at, payment_id, code) > (:afterSeen, :afterPayment, :afterCode)";
            params.addValue("afterSeen", Timestamp.from(afterSeen)).addValue("afterPayment", afterPaymentId)
                    .addValue("afterCode", afterCode);
        }
        return jdbc.query(sql + " ORDER BY first_seen_at, payment_id, code LIMIT :limit", params, (row, index) ->
                new Issue(row.getObject("payment_id", UUID.class), row.getString("code"),
                        row.getTimestamp("first_seen_at").toInstant(), row.getTimestamp("last_seen_at").toInstant()));
    }

    @Transactional(readOnly = true, timeout = 5)
    public EvidencePage evidence(UUID paymentId, String after, int limit) {
        String sql = """
                SELECT source, evidence_id, status, external_reference, amount_minor, occurred_at, imported_at
                FROM settlement_evidence WHERE payment_id = :payment
                """;
        var params = new MapSqlParameterSource("payment", paymentId).addValue("limit", limit + 1);
        if (after != null) {
            String[] fields = after.split(":", 2);
            if (fields.length != 2 || !fields[0].matches("GATEWAY|PROVIDER|BANK")
                    || !fields[1].matches(Inputs.IDEMPOTENCY_KEY)) {
                throw ApiException.invalid("INVALID_CURSOR");
            }
            params.addValue("source", fields[0]).addValue("evidenceId", fields[1]);
            sql += " AND (source, evidence_id) > (:source, :evidenceId)";
        }
        var lines = jdbc.query(sql + " ORDER BY source, evidence_id LIMIT :limit", params, (row, index) ->
                new EvidenceLine(Source.valueOf(row.getString("source")), row.getString("evidence_id"),
                        row.getString("status"), row.getString("external_reference"), row.getLong("amount_minor"),
                        row.getTimestamp("occurred_at").toInstant(), row.getTimestamp("imported_at").toInstant()));
        if (lines.size() <= limit) {
            return new EvidencePage(List.copyOf(lines), null);
        }
        var last = lines.get(limit - 1);
        return new EvidencePage(List.copyOf(lines.subList(0, limit)), last.source() + ":" + last.evidenceId());
    }

    public record Issue(UUID paymentId, String code, Instant firstSeenAt, Instant lastSeenAt) {}
    public record EvidenceLine(Source source, String evidenceId, String status, String externalReference, long amountMinor,
                               Instant occurredAt, Instant importedAt) {}
    public record EvidencePage(List<EvidenceLine> items, String nextCursor) {}
}
