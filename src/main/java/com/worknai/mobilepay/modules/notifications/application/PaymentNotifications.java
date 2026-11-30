package com.worknai.mobilepay.modules.notifications.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.config.FirebaseProperties;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class PaymentNotifications {
    private static final String VISIBLE =
            "'FUNDED','PROCESSING','PENDING_PROVIDER','UNKNOWN_PROVIDER','SUCCESS','FAILED','REVERSED','REFUND_PENDING','REFUNDED'";
    private static final Set<String> PUSH = Set.of("FUNDED", "PENDING_PROVIDER", "SUCCESS", "FAILED",
            "REVERSED", "REFUND_PENDING", "REFUNDED");
    private final JdbcTemplate jdbc;
    private final PayloadEncryption encryption;
    private final RateLimits limits;
    private final ObjectMapper mapper;
    private final boolean pushEnabled;

    PaymentNotifications(JdbcTemplate jdbc, PayloadEncryption encryption, RateLimits limits,
                         ObjectMapper mapper, FirebaseProperties firebase) {
        this.jdbc = jdbc;
        this.encryption = encryption;
        this.limits = limits;
        this.mapper = mapper;
        this.pushEnabled = firebase.enabled();
    }

    public boolean isPushEnabled() {
        return pushEnabled;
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

    public Feed feed(UUID owner, Instant before, int limit) {
        Timestamp cursor = before == null ? Timestamp.from(Instant.parse("2100-01-01T00:00:00Z")) : Timestamp.from(before);
        var items = jdbc.query("""
                SELECT source, id, category, event_type, channel_id, title, body, deep_link,
                       reference_id, reference_code, service, status, read_flag, created_at
                FROM (
                    SELECT 'PAYMENT' AS source,
                           e.id AS id,
                           'PAYMENT' AS category,
                           e.event_type AS event_type,
                           'payment_updates' AS channel_id,
                           CASE p.kind
                               WHEN 'PREPAID' THEN 'Mobile recharge'
                               WHEN 'DTH' THEN 'DTH recharge'
                               WHEN 'BBPS' THEN 'Bill payment'
                               ELSE 'Gift Me'
                           END || ' · ' || initcap(replace(lower(e.event_type), '_', ' ')) AS title,
                           'Amount ₹' || trim(trailing '.00' from to_char(p.amount_minor / 100.0, 'FM999999990.00')) ||
                           ' is ' || replace(lower(e.event_type), '_', ' ') || '.' AS body,
                           'mobilepay://transaction/' || e.payment_id::text AS deep_link,
                           e.payment_id AS reference_id,
                           NULL::varchar AS reference_code,
                           p.kind AS service,
                           e.event_type AS status,
                           (r.read_at IS NOT NULL) AS read_flag,
                           e.created_at AS created_at
                    FROM outbox_event e
                    JOIN payment p ON p.id = e.payment_id
                    LEFT JOIN payment_notification_read r ON r.event_id = e.id AND r.owner_id = p.owner_id
                    WHERE p.owner_id = ? AND e.event_type IN (%s) AND e.created_at < ?

                    UNION ALL

                    SELECT 'APP' AS source,
                           n.id AS id,
                           n.category AS category,
                           n.event_type AS event_type,
                           n.channel_id AS channel_id,
                           n.title AS title,
                           n.body AS body,
                           n.deep_link AS deep_link,
                           n.reference_id AS reference_id,
                           n.reference_code AS reference_code,
                           n.category AS service,
                           n.event_type AS status,
                           (n.read_at IS NOT NULL) AS read_flag,
                           n.created_at AS created_at
                    FROM user_notification n
                    WHERE n.owner_id = ? AND n.created_at < ?
                ) unified
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """.formatted(VISIBLE), (row, index) -> new FeedItem(
                row.getString("source"),
                row.getLong("id"),
                row.getString("category"),
                row.getString("event_type"),
                row.getString("channel_id"),
                row.getString("title"),
                row.getString("body"),
                row.getString("deep_link"),
                row.getObject("reference_id", UUID.class),
                row.getString("reference_code"),
                row.getString("service"),
                row.getString("status"),
                row.getBoolean("read_flag"),
                row.getTimestamp("created_at").toInstant()
        ), owner, cursor, owner, cursor, limit + 1);

        Instant nextBefore = items.size() > limit ? items.get(limit - 1).createdAt() : null;
        long unreadPayments = jdbc.queryForObject("""
                SELECT count(*) FROM outbox_event e
                JOIN payment p ON p.id = e.payment_id
                LEFT JOIN payment_notification_read r ON r.event_id = e.id AND r.owner_id = p.owner_id
                WHERE p.owner_id = ? AND e.event_type IN (%s) AND r.read_at IS NULL
                """.formatted(VISIBLE), Long.class, owner);
        long unreadApp = jdbc.queryForObject("""
                SELECT count(*) FROM user_notification WHERE owner_id = ? AND read_at IS NULL
                """, Long.class, owner);
        return new Feed(items.stream().limit(limit).toList(), nextBefore, unreadPayments + unreadApp, pushEnabled);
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

    public void markAppNotificationRead(UUID owner, long id) {
        int updated = jdbc.update("""
                UPDATE user_notification SET read_at = coalesce(read_at, now())
                WHERE id = ? AND owner_id = ?
                """, id, owner);
        if (updated == 0) {
            throw ApiException.missing();
        }
    }

    @Transactional
    public void markAllRead(UUID owner) {
        jdbc.update("""
                INSERT INTO payment_notification_read (owner_id, event_id)
                SELECT p.owner_id, e.id
                FROM outbox_event e
                JOIN payment p ON p.id = e.payment_id
                LEFT JOIN payment_notification_read r ON r.event_id = e.id AND r.owner_id = p.owner_id
                WHERE p.owner_id = ? AND e.event_type IN (%s) AND r.read_at IS NULL
                ON CONFLICT DO NOTHING
                """.formatted(VISIBLE), owner);
        jdbc.update("""
                UPDATE user_notification SET read_at = now()
                WHERE owner_id = ? AND read_at IS NULL
                """, owner);
    }

    @Transactional
    public void register(UUID owner, UUID session, String token, String platform, String deviceId, String appVersion) {
        if (!pushEnabled) {
            throw ApiException.unavailable("PUSH_UNAVAILABLE");
        }
        limits.count("push-registration", owner.toString(), 20, 60_000);
        boolean active = jdbc.query("""
                SELECT id FROM auth_session WHERE id = ? AND owner_id = ? AND revoked_at IS NULL
                AND expires_at > now() FOR UPDATE
                """, (row, index) -> row.getObject(1, UUID.class), session, owner).contains(session);
        if (!active) {
            throw ApiException.missing();
        }
        String cleanPlatform = (platform == null || platform.isBlank()) ? "ANDROID" : platform.strip().toUpperCase();
        String cleanDeviceId = (deviceId == null || deviceId.isBlank()) ? null : deviceId.strip();
        String cleanVersion = (appVersion == null || appVersion.isBlank()) ? null : appVersion.strip();
        String hash = Crypto.sha256(token.getBytes(StandardCharsets.UTF_8));
        byte[] encrypted = encryption.encrypt("push:" + session, token.getBytes(StandardCharsets.UTF_8));

        jdbc.update("DELETE FROM notification_device WHERE token_hash = ? AND session_id <> ?", hash, session);
        if (cleanDeviceId != null) {
            jdbc.update("""
                    DELETE FROM notification_device d USING auth_session s
                    WHERE d.session_id = s.id AND s.owner_id = ? AND d.device_id = ? AND d.session_id <> ?
                    """, owner, cleanDeviceId, session);
        }
        jdbc.update("""
                INSERT INTO notification_device (session_id, token_hash, encrypted_token, platform, device_id, app_version, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, now())
                ON CONFLICT (session_id) DO UPDATE
                SET token_hash = EXCLUDED.token_hash,
                    encrypted_token = EXCLUDED.encrypted_token,
                    platform = EXCLUDED.platform,
                    device_id = COALESCE(EXCLUDED.device_id, notification_device.device_id),
                    app_version = COALESCE(EXCLUDED.app_version, notification_device.app_version),
                    registered_at = now(),
                    updated_at = now()
                """, session, hash, encrypted, cleanPlatform, cleanDeviceId, cleanVersion);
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

    @Transactional
    public long notifyUser(UUID ownerId, String category, String eventType, String channelId,
                           String title, String body, String deepLink,
                           UUID referenceId, String referenceCode, Map<String, Object> metadata) {
        String metaJson = metadata == null || metadata.isEmpty() ? null : mapper.writeValueAsString(metadata);
        Long id = jdbc.queryForObject("""
                INSERT INTO user_notification
                    (owner_id, category, event_type, channel_id, title, body, deep_link, reference_id, reference_code, metadata)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                RETURNING id
                """, Long.class, ownerId, category, eventType, channelId, title, body,
                deepLink, referenceId, referenceCode, metaJson);
        if (pushEnabled && id != null) {
            jdbc.update("""
                    INSERT INTO user_notification_push (session_id, notification_id)
                    SELECT d.session_id, ?
                    FROM auth_session s
                    JOIN notification_device d ON d.session_id = s.id
                    WHERE s.owner_id = ? AND s.revoked_at IS NULL AND s.expires_at > now()
                    ON CONFLICT DO NOTHING
                    """, id, ownerId);
        }
        return id == null ? 0L : id;
    }

    public record Event(long id, UUID transactionId, String status, String service, Instant createdAt, boolean read) {}
    public record Inbox(List<Event> notifications, Long nextBeforeId, boolean pushEnabled) {}
    public record FeedItem(String source, long id, String category, String eventType, String channelId,
                           String title, String body, String deepLink, UUID referenceId, String referenceCode,
                           String service, String status, boolean read, Instant createdAt) {}
    public record Feed(List<FeedItem> items, Instant nextBefore, long unreadCount, boolean pushEnabled) {}
}
