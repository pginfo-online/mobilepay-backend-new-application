package com.worknai.mobilepay.modules.admin.persistence;

import com.worknai.mobilepay.common.ApiException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class AdminReporting {
    private static final ZoneId REPORT_ZONE = ZoneId.of("Asia/Kolkata");
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    AdminReporting(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Dashboard dashboard(LocalDate from, LocalDate to) {
        Range range = range(from, to);
        var params = range.parameters();
        var payments = jdbc.query("""
                SELECT kind, status, count(*) AS payment_count, sum(amount_minor) AS requested_minor
                FROM payment WHERE created_at >= :start AND created_at < :end
                GROUP BY kind, status ORDER BY kind, status
                """, params, (row, index) -> new PaymentTotal(row.getString("kind"), row.getString("status"),
                row.getLong("payment_count"), row.getBigDecimal("requested_minor")));
        var booked = jdbc.query("""
                SELECT event_type, count(*) AS entries, sum(amount_minor) AS amount_minor
                FROM ledger_journal WHERE booked_at >= :start AND booked_at < :end
                GROUP BY event_type ORDER BY event_type
                """, params, (row, index) -> new BookedTotal(row.getString("event_type"),
                row.getLong("entries"), row.getBigDecimal("amount_minor")));
        long issues = jdbc.queryForObject("""
                SELECT count(*) FROM reconciliation_issue WHERE resolved_at IS NULL
                """, new MapSqlParameterSource(), Long.class);
        return new Dashboard(range.from(), range.to(), REPORT_ZONE.getId(), "INR", payments, booked, issues);
    }

    @Transactional(readOnly = true, timeout = 5)
    public LedgerReport ledger(LocalDate from, LocalDate to) {
        Range range = range(from, to);
        var lines = jdbc.query("""
                SELECT (booked_at AT TIME ZONE :zone)::date AS business_date, event_type,
                       count(*) AS entries, sum(amount_minor) AS amount_minor
                FROM ledger_journal WHERE booked_at >= :start AND booked_at < :end
                GROUP BY business_date, event_type ORDER BY business_date, event_type
                """, range.parameters().addValue("zone", REPORT_ZONE.getId()),
                (row, index) -> new LedgerLine(row.getObject("business_date", LocalDate.class),
                        row.getString("event_type"), row.getLong("entries"), row.getBigDecimal("amount_minor")));
        return new LedgerReport(range.from(), range.to(), REPORT_ZONE.getId(), "INR", lines);
    }

    @Transactional(readOnly = true, timeout = 5)
    public AuditPage audit(UUID staffId, UUID subjectId, String action, Long before, int limit) {
        String sql = """
                SELECT id, staff_actor_id, actor_id, subject_id, action, reason_code, occurred_at
                FROM audit_event WHERE true
                """;
        var params = new MapSqlParameterSource("limit", limit + 1);
        if (staffId != null) {
            sql += " AND staff_actor_id = :staff";
            params.addValue("staff", staffId);
        }
        if (subjectId != null) {
            sql += " AND subject_id = :subject";
            params.addValue("subject", subjectId);
        }
        if (action != null) {
            sql += " AND action = :action";
            params.addValue("action", action);
        }
        if (before != null) {
            sql += " AND id < :before";
            params.addValue("before", before);
        }
        var rows = jdbc.query(sql + " ORDER BY id DESC LIMIT :limit", params, (row, index) ->
                new AuditEvent(row.getLong("id"), row.getObject("staff_actor_id", UUID.class),
                        row.getObject("actor_id", UUID.class), row.getObject("subject_id", UUID.class),
                        row.getString("action"), row.getString("reason_code"),
                        row.getTimestamp("occurred_at").toInstant()));
        return rows.size() <= limit ? new AuditPage(List.copyOf(rows), null)
                : new AuditPage(List.copyOf(rows.subList(0, limit)), rows.get(limit - 1).id());
    }

    private Range range(LocalDate from, LocalDate to) {
        LocalDate tomorrow = LocalDate.now(clock.withZone(REPORT_ZONE)).plusDays(1);
        LocalDate end = to == null ? tomorrow : to;
        if (end.isBefore(LocalDate.of(1970, 1, 2)) || end.isAfter(tomorrow)) {
            throw ApiException.invalid("INVALID_REPORT_RANGE");
        }
        LocalDate start = from == null ? end.minusDays(7) : from;
        if (start.isBefore(LocalDate.of(1970, 1, 1)) || !start.isBefore(end) || ChronoUnit.DAYS.between(start, end) > 31) {
            throw ApiException.invalid("INVALID_REPORT_RANGE");
        }
        return new Range(start, end);
    }

    private record Range(LocalDate from, LocalDate to) {
        MapSqlParameterSource parameters() {
            return new MapSqlParameterSource("start", Timestamp.from(from.atStartOfDay(REPORT_ZONE).toInstant()))
                    .addValue("end", Timestamp.from(to.atStartOfDay(REPORT_ZONE).toInstant()));
        }
    }

    public record PaymentTotal(String kind, String status, long payments, BigDecimal requestedAmountMinor) {}
    public record BookedTotal(String eventType, long entries, BigDecimal amountMinor) {}
    public record Dashboard(LocalDate from, LocalDate to, String timeZone, String currency, List<PaymentTotal> payments,
                            List<BookedTotal> booked, long openReconciliationIssues) {}
    public record LedgerLine(LocalDate date, String eventType, long entries, BigDecimal amountMinor) {}
    public record LedgerReport(LocalDate from, LocalDate to, String timeZone, String currency, List<LedgerLine> lines) {}
    public record AuditEvent(long id, UUID staffActorId, UUID customerActorId, UUID subjectId, String action,
                             String reasonCode, java.time.Instant occurredAt) {}
    public record AuditPage(List<AuditEvent> items, Long nextBefore) {}
}
