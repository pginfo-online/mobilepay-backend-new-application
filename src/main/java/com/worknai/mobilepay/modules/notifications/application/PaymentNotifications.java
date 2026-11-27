package com.worknai.mobilepay.modules.notifications.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentNotifications {
    private static final String VISIBLE =
            "'FUNDED','PROCESSING','PENDING_PROVIDER','UNKNOWN_PROVIDER','SUCCESS','FAILED','REVERSED','REFUND_PENDING','REFUNDED'";
    private static final Set<String> PUSH = Set.of("FUNDED", "PENDING_PROVIDER", "SUCCESS", "FAILED",
            "REVERSED", "REFUND_PENDING", "REFUNDED");
    private final JdbcTemplate jdbc;
    private final PayloadEncryption encryption;
    private final RateLimits limits;
    private final boolean pushEnabled;

    PaymentNotifications(JdbcTemplate jdbc, PayloadEncryption encryption, RateLimits limits,
                         @Value("${mobilepay.firebase.enabled:false}") boolean pushEnabled) {
        this.jdbc = jdbc;
        this.encryption = encryption;
        this.limits = limits;
        this.pushEnabled = pushEnabled;
    }

    public Inbox inbox(UUID owner, Long before, int limit) {
        var events = jdbc.query("""
                SELECT e.id, e.payment_id, e.event_type, p.kind, e.created_at, r.read_at
                FROM outbox_event e
                JOIN payment p ON p.id = e.payment_id
                LEFT JOIN payment_notification_read r ON r.event_id = e.id AND r.owner_id = p.owner_id
                WHERE p.owner_id = ? AND e.id < ? AND e.event_type IN (%s)
                ORDER BY e.id DESC LIMIT ?
                """.formatted(VISIBLE), (row, index) -> new Event(
                row.getLong(1), row.getObject(2, UUID.class), row.getString(3), row.getString(4),
                row.getTimestamp(5).toInstant(), row.getTimestamp(6) != null), owner,
                before == null ? Long.MAX_VALUE : before, limit + 1);
        Long next = events.size() > limit ? events.get(limit - 1).id() : null;
        return new Inbox(events.stream().limit(limit).toList(), next, pushEnabled);
    }

    public void markRead(UUID owner, long event) {
        boolean accessible = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM outbox_event e JOIN payment p ON p.id = e.payment_id
                WHERE p.owner_id = ? AND e.id = ? AND e.event_type IN (%s))
                """.formatted(VISIBLE), Boolean.class, owner, event));
        if (!accessible) {
            throw ApiException.missing();
        }
        jdbc.update("""
                INSERT INTO payment_notification_read (owner_id, event_id) VALUES (?, ?)
                ON CONFLICT DO NOTHING
                """, owner, event);
    }

    @Transactional
    public void register(UUID owner, UUID session, String token) {
        if (!pushEnabled) {
            throw ApiException.unavailable("PUSH_UNAVAILABLE");
        }
        limits.count("push-registration", owner.toString(), 12, 60_000);
        boolean active = jdbc.query("""
                SELECT id FROM auth_session WHERE id = ? AND owner_id = ? AND revoked_at IS NULL
                AND expires_at > now() FOR UPDATE
                """, (row, index) -> row.getObject(1, UUID.class), session, owner).contains(session);
        if (!active) {
            throw ApiException.missing();
        }
        String hash = Crypto.sha256(token.getBytes(StandardCharsets.UTF_8));
        byte[] encrypted = encryption.encrypt("push:" + session, token.getBytes(StandardCharsets.UTF_8));
        jdbc.update("DELETE FROM notification_device WHERE token_hash = ? AND session_id <> ?", hash, session);
        jdbc.update("""
                INSERT INTO notification_device (session_id, token_hash, encrypted_token) VALUES (?, ?, ?)
                ON CONFLICT (session_id) DO UPDATE
                SET token_hash = EXCLUDED.token_hash, encrypted_token = EXCLUDED.encrypted_token, registered_at = now()
                """, session, hash, encrypted);
    }

    public void unregister(UUID session) {
        jdbc.update("DELETE FROM notification_device WHERE session_id = ?", session);
    }

    public void enqueue(long event, UUID payment, String status) {
        if (!pushEnabled || !PUSH.contains(status)) {
            return;
        }
        jdbc.update("""
                INSERT INTO notification_push (session_id, event_id)
                SELECT d.session_id, ? FROM payment p JOIN auth_session s ON p.owner_id = s.owner_id
                JOIN notification_device d ON s.id = d.session_id
                WHERE p.id = ? AND s.revoked_at IS NULL AND s.expires_at > now()
                ON CONFLICT DO NOTHING
                """, event, payment);
    }

    public record Event(long id, UUID transactionId, String status, String service, Instant createdAt, boolean read) {}
    public record Inbox(List<Event> notifications, Long nextBeforeId, boolean pushEnabled) {}
}
