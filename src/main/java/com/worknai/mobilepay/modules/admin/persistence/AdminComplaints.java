package com.worknai.mobilepay.modules.admin.persistence;

import com.worknai.mobilepay.common.ApiException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class AdminComplaints {
    private static final String QUERY = """
            SELECT b.id, b.payment_id, b.owner_id, b.complaint_type,
                CASE WHEN b.status = 'SUBMITTING' AND b.created_at < now() - interval '2 minutes'
                     THEN 'UNKNOWN' ELSE b.status END AS registration_status,
                b.provider_complaint_id, b.created_at, coalesce(r.status, 'OPEN') AS review_status,
                coalesce(r.revision, 0) AS revision, r.updated_at
            FROM bill_complaint b LEFT JOIN admin_complaint_review r ON r.complaint_id = b.id
            WHERE true
            """;
    private static final RowMapper<Complaint> COMPLAINT = (row, index) -> {
        var updated = row.getTimestamp("updated_at");
        return new Complaint(row.getObject("id", UUID.class), row.getObject("payment_id", UUID.class),
                row.getObject("owner_id", UUID.class), row.getString("complaint_type"), row.getString("registration_status"),
                row.getString("provider_complaint_id"), row.getTimestamp("created_at").toInstant(),
                Status.valueOf(row.getString("review_status")), row.getLong("revision"),
                updated == null ? null : updated.toInstant());
    };

    private final NamedParameterJdbcTemplate jdbc;

    AdminComplaints(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, timeout = 5)
    public AdminPage<Complaint> list(UUID paymentId, Status status, String cursor, int limit) {
        var params = new MapSqlParameterSource();
        String sql = QUERY;
        if (paymentId != null) {
            sql += " AND b.payment_id = :payment";
            params.addValue("payment", paymentId);
        }
        if (status == Status.OPEN) {
            sql += " AND r.complaint_id IS NULL";
        } else if (status != null) {
            sql += " AND r.status = :status";
            params.addValue("status", status.name());
        }
        return AdminPage.fetch(jdbc, sql, "b", params, COMPLAINT, cursor, limit);
    }

    public Complaint find(UUID id) {
        return jdbc.query(QUERY + " AND b.id = :id", new MapSqlParameterSource("id", id), COMPLAINT)
                .stream().findFirst().orElseThrow(ApiException::missing);
    }

    public void lock(UUID id) {
        jdbc.query("SELECT id FROM bill_complaint WHERE id = :id FOR UPDATE", new MapSqlParameterSource("id", id),
                (row, index) -> row.getObject("id", UUID.class)).stream().findFirst().orElseThrow(ApiException::missing);
    }

    public void save(UUID id, Status status) {
        jdbc.update("""
                INSERT INTO admin_complaint_review (complaint_id, status, revision) VALUES (:id, :status, 1)
                ON CONFLICT (complaint_id) DO UPDATE
                SET status = excluded.status, revision = admin_complaint_review.revision + 1, updated_at = now()
                """, new MapSqlParameterSource("id", id).addValue("status", status.name()));
    }

    public enum Status { OPEN, IN_REVIEW, ESCALATED, CLOSED }

    public record Complaint(UUID id, UUID paymentId, UUID ownerId, String type, String registrationStatus,
                            String providerComplaintId, Instant createdAt, Status reviewStatus, long revision,
                            Instant reviewedAt) implements AdminPage.Entry {}
}
