package com.worknai.mobilepay.modules.payments.infrastructure;

import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentStore {
    private final JdbcTemplate jdbc;

    public PaymentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Payment> byKey(UUID owner, String key) {
        return query("SELECT * FROM payment WHERE owner_id = ? AND idempotency_key = ?", owner, key);
    }

    public Optional<Payment> owned(UUID owner, UUID id) {
        return query("SELECT * FROM payment WHERE owner_id = ? AND id = ?", owner, id);
    }

    public Optional<Payment> byId(UUID id) {
        return query("SELECT * FROM payment WHERE id = ?", id);
    }

    public Optional<Payment> byOrder(String orderId) {
        return query("SELECT * FROM payment WHERE order_id = ?", orderId);
    }

    public Map<UUID, Payment> byIds(Collection<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        return jdbc.query("SELECT * FROM payment WHERE id IN (" + placeholders + ")", this::map, ids.toArray())
                .stream().collect(Collectors.toMap(Payment::id, Function.identity()));
    }

    public List<Payment> history(UUID owner, Instant before, UUID beforeId, int limit) {
        if (before == null) {
            return jdbc.query("SELECT * FROM payment WHERE owner_id = ? ORDER BY created_at DESC, id DESC LIMIT ?",
                    this::map, owner, limit);
        }
        return jdbc.query("""
                SELECT * FROM payment WHERE owner_id = ? AND (created_at, id) < (?, ?)
                ORDER BY created_at DESC, id DESC LIMIT ?
                """, this::map, owner, Timestamp.from(before), beforeId, limit);
    }

    public boolean insert(UUID id, UUID owner, ServiceKind kind, String key, String hash, UUID billContext,
                          long amount, byte[] target, Instant expires) {
        return jdbc.update("""
                INSERT INTO payment (id, owner_id, kind, idempotency_key, request_hash, bill_context_id,
                    amount_minor, encrypted_target, checkout_expires_at, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'CREATED') ON CONFLICT DO NOTHING
                """, id, owner, kind.name(), key, hash, billContext, amount, target, Timestamp.from(expires)) == 1;
    }

    private Optional<Payment> query(String sql, Object... values) {
        return jdbc.query(sql, this::map, values).stream().findFirst();
    }

    private Payment map(ResultSet row, int number) throws SQLException {
        return new Payment(row.getObject("id", UUID.class), row.getObject("owner_id", UUID.class),
                ServiceKind.valueOf(row.getString("kind")), row.getLong("amount_minor"),
                PaymentStatus.valueOf(row.getString("status")), row.getString("request_hash"),
                row.getBytes("encrypted_target"), row.getTimestamp("checkout_expires_at").toInstant(),
                row.getString("order_id"), row.getString("capture_id"), row.getString("provider_reference"),
                row.getString("network_reference"), row.getObject("provider_debit_minor", Long.class),
                row.getString("refund_id"), row.getString("last_issue"),
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());
    }
}
