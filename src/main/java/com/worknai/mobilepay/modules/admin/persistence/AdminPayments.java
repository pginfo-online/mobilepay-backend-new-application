package com.worknai.mobilepay.modules.admin.persistence;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class AdminPayments {
    private static final String PAYMENTS = """
            SELECT p.id, p.owner_id, p.kind, p.status, p.amount_minor, p.provider_debit_minor, p.order_id,
                   p.capture_id, p.provider_reference, p.refund_id, p.last_issue, p.created_at, p.updated_at
            FROM payment p WHERE true
            """;
    private static final RowMapper<PaymentRow> PAYMENT = (row, index) -> new PaymentRow(row.getObject("id", UUID.class),
            row.getObject("owner_id", UUID.class), ServiceKind.valueOf(row.getString("kind")),
            PaymentStatus.valueOf(row.getString("status")), row.getLong("amount_minor"),
            row.getObject("provider_debit_minor", Long.class), row.getString("order_id"), row.getString("capture_id"),
            row.getString("provider_reference"), row.getString("refund_id"), row.getString("last_issue"),
            row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());

    private final NamedParameterJdbcTemplate jdbc;

    AdminPayments(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, timeout = 5)
    public AdminPage<PaymentRow> payments(Filter filter, boolean refundsOnly, String cursor, int limit) {
        String sql = PAYMENTS;
        var params = new MapSqlParameterSource();
        if (refundsOnly) {
            sql += " AND p.status IN ('FAILED','REVERSED','REFUND_PENDING','REFUNDED')";
        }
        if (filter.ownerId() != null) {
            sql += " AND p.owner_id = :owner";
            params.addValue("owner", filter.ownerId());
        }
        if (filter.status() != null) {
            sql += " AND p.status = :status";
            params.addValue("status", filter.status().name());
        }
        if (filter.kind() != null) {
            sql += " AND p.kind = :kind";
            params.addValue("kind", filter.kind().name());
        }
        if (filter.reference() != null) {
            sql += """
                     AND (p.order_id = :reference OR p.capture_id = :reference
                         OR p.provider_reference = :reference OR p.refund_id = :reference)
                    """;
            params.addValue("reference", filter.reference());
        }
        return AdminPage.fetch(jdbc, sql, "p", params, PAYMENT, cursor, limit);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public PaymentDetail payment(UUID id) {
        var params = new MapSqlParameterSource("id", id);
        var payment = jdbc.query(PAYMENTS + " AND p.id = :id", params, PAYMENT).stream().findFirst()
                .orElseThrow(ApiException::missing);
        var work = jdbc.query("SELECT stage, attempt, run_at, lease_until FROM payment_work WHERE payment_id = :id",
                params, (row, index) -> {
                    Timestamp lease = row.getTimestamp("lease_until");
                    return new Work(row.getString("stage"), row.getInt("attempt"), row.getTimestamp("run_at").toInstant(),
                            lease == null ? null : lease.toInstant());
                }).stream().findFirst().orElse(null);
        return new PaymentDetail(payment, work);
    }

    @Transactional(readOnly = true, timeout = 5)
    public List<Journal> journal(UUID id) {
        var params = new MapSqlParameterSource("id", id);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM payment WHERE id = :id)",
                params, Boolean.class))) {
            throw ApiException.missing();
        }
        return jdbc.query("""
                SELECT event_type, debit_account, credit_account, amount_minor, booked_at
                FROM ledger_journal WHERE payment_id = :id ORDER BY booked_at, event_type
                """, params, (row, index) -> new Journal(row.getString("event_type"), row.getString("debit_account"),
                row.getString("credit_account"), row.getLong("amount_minor"), row.getTimestamp("booked_at").toInstant()));
    }

    public Map<String, UUID> byCaptureIds(List<String> captures) {
        if (captures.isEmpty()) {
            return Map.of();
        }
        return jdbc.query("SELECT capture_id, id FROM payment WHERE capture_id IN (:captures)",
                new MapSqlParameterSource("captures", captures), rows -> {
                    Map<String, UUID> ids = new HashMap<>();
                    while (rows.next()) {
                        ids.put(rows.getString("capture_id"), rows.getObject("id", UUID.class));
                    }
                    return ids;
                });
    }

    public record Filter(UUID ownerId, PaymentStatus status, ServiceKind kind, String reference) {}
    public record PaymentRow(UUID id, UUID ownerId, ServiceKind kind, PaymentStatus status, long amountMinor,
                             Long providerDebitMinor, String orderId, String captureId, String providerReference,
                             String refundId, String lastIssue, Instant createdAt, Instant updatedAt) implements AdminPage.Entry {}
    public record PaymentDetail(PaymentRow payment, Work work) {}
    public record Work(String stage, int attempt, Instant runAt, Instant leaseUntil) {}
    public record Journal(String eventType, String debitAccount, String creditAccount, long amountMinor, Instant bookedAt) {}
}
