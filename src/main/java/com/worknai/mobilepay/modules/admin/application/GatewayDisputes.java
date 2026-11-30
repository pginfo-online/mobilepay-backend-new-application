package com.worknai.mobilepay.modules.admin.application;

import com.worknai.mobilepay.common.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

@Service
public class GatewayDisputes {
    public static final String DISPUTE_ID = "[0-9]{1,32}";
    private final JdbcTemplate jdbc;

    GatewayDisputes(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final String SELECT = """
            SELECT d.*, p.id AS payment FROM cashfree_dispute d
            JOIN payment p ON p.order_id = d.order_id AND p.capture_id = d.capture_id
            """;

    private static final RowMapper<Dispute> ROW = (rs, row) -> {
        var deadline = rs.getTimestamp("respond_by");
        return new Dispute(rs.getString("id"), rs.getObject("payment", UUID.class), rs.getString("capture_id"),
                rs.getLong("amount_minor"), null, "INR", rs.getString("status"), rs.getString("phase"),
                rs.getString("reason"), rs.getTimestamp("created_at").toInstant(),
                deadline == null ? null : deadline.toInstant());
    };

    public Page list(int limit, int skip) {
        var rows = jdbc.query(SELECT + " ORDER BY d.created_at DESC, d.id DESC LIMIT ? OFFSET ?", ROW, limit + 1, skip);
        return rows.size() > limit ? new Page(List.copyOf(rows.subList(0, limit)), skip + limit) : new Page(rows, null);
    }

    public Dispute get(String id) {
        return jdbc.query(SELECT + " WHERE d.id = ?", ROW, id).stream().findFirst().orElseThrow(ApiException::missing);
    }

    public record Dispute(String id, UUID paymentId, String captureId, long amountMinor, Long deductedAmountMinor,
                          String currency, String status, String phase, String reasonCode, Instant createdAt,
                          Instant respondBy) {}
    public record Page(List<Dispute> items, Integer nextSkip) {}
}
