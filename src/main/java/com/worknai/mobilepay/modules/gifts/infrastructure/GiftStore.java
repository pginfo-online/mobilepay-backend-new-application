package com.worknai.mobilepay.modules.gifts.infrastructure;

import com.worknai.mobilepay.modules.gifts.domain.GiftOrder;
import com.worknai.mobilepay.modules.gifts.domain.GiftStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class GiftStore {
    private final JdbcTemplate jdbc;

    public GiftStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean insert(UUID id, String giftCode, String category, UUID senderId, String senderName,
                          String recipientPhone, String recipientName, String occasion,
                          byte[] encryptedMessage, byte[] encryptedDetails, String summaryJson,
                          long amountMinor, UUID paymentId, Instant expiresAt) {
        return jdbc.update("""
                INSERT INTO gift_order (
                    id, gift_code, category, sender_id, sender_name, recipient_phone, recipient_name,
                    occasion, encrypted_message, encrypted_details, summary_json, amount_minor,
                    payment_id, status, expires_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, 'PAYMENT_PENDING', ?)
                ON CONFLICT DO NOTHING
                """, id, giftCode, category, senderId, senderName, recipientPhone, recipientName,
                occasion, encryptedMessage, encryptedDetails, summaryJson, amountMinor,
                paymentId, Timestamp.from(expiresAt)) == 1;
    }

    public Optional<GiftOrder> byId(UUID id) {
        return query("SELECT * FROM gift_order WHERE id = ?", id);
    }

    public Optional<GiftOrder> byCode(String code) {
        return query("SELECT * FROM gift_order WHERE gift_code = ?", code);
    }

    public Optional<GiftOrder> byCodeForUpdate(String code) {
        return query("SELECT * FROM gift_order WHERE gift_code = ? FOR UPDATE", code);
    }

    public Optional<GiftOrder> byIdForUpdate(UUID id) {
        return query("SELECT * FROM gift_order WHERE id = ? FOR UPDATE", id);
    }

    public Optional<GiftOrder> byIdForSweep(UUID id) {
        return query("SELECT * FROM gift_order WHERE id = ? FOR UPDATE SKIP LOCKED", id);
    }

    public Optional<GiftOrder> byPaymentId(UUID paymentId) {
        return query("SELECT * FROM gift_order WHERE payment_id = ?", paymentId);
    }

    public Optional<GiftOrder> byPaymentIdForUpdate(UUID paymentId) {
        return query("SELECT * FROM gift_order WHERE payment_id = ? FOR UPDATE", paymentId);
    }

    public List<GiftOrder> sentBy(UUID senderId, Instant before, UUID beforeId, int limit) {
        if (before == null) {
            return jdbc.query("""
                    SELECT * FROM gift_order WHERE sender_id = ?
                    ORDER BY created_at DESC, id DESC LIMIT ?
                    """, this::map, senderId, limit);
        }
        return jdbc.query("""
                SELECT * FROM gift_order WHERE sender_id = ? AND (created_at, id) < (?, ?)
                ORDER BY created_at DESC, id DESC LIMIT ?
                """, this::map, senderId, Timestamp.from(before), beforeId, limit);
    }

    public List<GiftOrder> receivedBy(UUID ownerId, String phone, Instant before, UUID beforeId, int limit) {
        if (phone == null || phone.isBlank()) {
            if (before == null) {
                return jdbc.query("""
                        SELECT * FROM gift_order WHERE claimed_by = ?
                        ORDER BY created_at DESC, id DESC LIMIT ?
                        """, this::map, ownerId, limit);
            }
            return jdbc.query("""
                    SELECT * FROM gift_order WHERE claimed_by = ? AND (created_at, id) < (?, ?)
                    ORDER BY created_at DESC, id DESC LIMIT ?
                    """, this::map, ownerId, Timestamp.from(before), beforeId, limit);
        }
        if (before == null) {
            return jdbc.query("""
                    SELECT * FROM gift_order
                    WHERE (claimed_by = ? OR (recipient_phone = ? AND status <> 'PAYMENT_PENDING'
                        AND EXISTS (SELECT 1 FROM payment WHERE id = gift_order.payment_id AND capture_id IS NOT NULL)))
                    ORDER BY created_at DESC, id DESC LIMIT ?
                    """, this::map, ownerId, phone, limit);
        }
        return jdbc.query("""
                SELECT * FROM gift_order
                WHERE (claimed_by = ? OR (recipient_phone = ? AND status <> 'PAYMENT_PENDING'
                    AND EXISTS (SELECT 1 FROM payment WHERE id = gift_order.payment_id AND capture_id IS NOT NULL)))
                  AND (created_at, id) < (?, ?)
                ORDER BY created_at DESC, id DESC LIMIT ?
                """, this::map, ownerId, phone, Timestamp.from(before), beforeId, limit);
    }

    public List<GiftOrder> claimableForPhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT * FROM gift_order
                WHERE recipient_phone = ? AND status = 'READY_TO_CLAIM' AND expires_at > now()
                ORDER BY created_at DESC LIMIT 20
                """, this::map, phone);
    }

    public void updateStatus(UUID giftId, GiftStatus status, String lastError) {
        jdbc.update("""
                UPDATE gift_order
                SET status = ?, last_error = COALESCE(?, last_error), updated_at = now()
                WHERE id = ?
                """, status.name(), lastError, giftId);
    }

    public void markReadyToClaim(UUID giftId, Instant expiresAt) {
        jdbc.update("""
                UPDATE gift_order
                SET status = 'READY_TO_CLAIM', expires_at = ?, updated_at = now()
                WHERE id = ? AND status = 'PAYMENT_PENDING'
                """, Timestamp.from(expiresAt), giftId);
    }

    public void markClaimed(UUID giftId, UUID claimedBy, String idempotencyKey) {
        jdbc.update("""
                UPDATE gift_order
                SET status = 'CLAIMED', claimed_by = ?, claimed_at = now(),
                    claim_idempotency_key = ?, updated_at = now()
                WHERE id = ?
                """, claimedBy, idempotencyKey, giftId);
    }

    public void markFulfilled(UUID giftId) {
        jdbc.update("""
                UPDATE gift_order
                SET status = 'FULFILLED', fulfilled_at = coalesce(fulfilled_at, now()), updated_at = now()
                WHERE id = ?
                """, giftId);
    }

    public void markReminderSent(UUID giftId) {
        jdbc.update("UPDATE gift_order SET reminder_sent_at = now(), updated_at = now() WHERE id = ?", giftId);
    }

    public List<UUID> dueForExpiry(int limit) {
        return jdbc.queryForList("""
                SELECT id FROM gift_order
                WHERE status = 'READY_TO_CLAIM' AND expires_at <= now()
                ORDER BY expires_at ASC LIMIT ?
                """, UUID.class, limit);
    }

    public List<UUID> dueForReminder(int delayHours, int limit) {
        return jdbc.queryForList("""
                SELECT id FROM gift_order
                WHERE status = 'READY_TO_CLAIM'
                  AND reminder_sent_at IS NULL
                  AND expires_at > now() + interval '2 hours'
                  AND updated_at <= now() - (? * interval '1 hour')
                ORDER BY expires_at ASC LIMIT ?
                """, UUID.class, delayHours, limit);
    }

    public void recordEvent(UUID giftId, UUID actorId, String eventType, String detail) {
        jdbc.update("""
                INSERT INTO gift_event (gift_id, actor_id, event_type, detail)
                VALUES (?, ?, ?, ?)
                """, giftId, actorId, eventType, detail);
    }

    private Optional<GiftOrder> query(String sql, Object... args) {
        return jdbc.query(sql, this::map, args).stream().findFirst();
    }

    private GiftOrder map(ResultSet row, int index) throws SQLException {
        Timestamp claimedAt = row.getTimestamp("claimed_at");
        Timestamp reminderSentAt = row.getTimestamp("reminder_sent_at");
        Timestamp fulfilledAt = row.getTimestamp("fulfilled_at");
        return new GiftOrder(
                row.getObject("id", UUID.class),
                row.getString("gift_code"),
                row.getString("category"),
                row.getObject("sender_id", UUID.class),
                row.getString("sender_name"),
                row.getString("recipient_phone"),
                row.getString("recipient_name"),
                row.getString("occasion"),
                row.getBytes("encrypted_message"),
                row.getBytes("encrypted_details"),
                row.getString("summary_json"),
                row.getLong("amount_minor"),
                row.getObject("payment_id", UUID.class),
                GiftStatus.valueOf(row.getString("status")),
                row.getObject("claimed_by", UUID.class),
                claimedAt == null ? null : claimedAt.toInstant(),
                row.getString("claim_idempotency_key"),
                row.getTimestamp("expires_at").toInstant(),
                reminderSentAt == null ? null : reminderSentAt.toInstant(),
                fulfilledAt == null ? null : fulfilledAt.toInstant(),
                row.getString("last_error"),
                row.getTimestamp("created_at").toInstant(),
                row.getTimestamp("updated_at").toInstant()
        );
    }
}
