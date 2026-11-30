package com.worknai.mobilepay.modules.payments.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentWork {
    public enum Stage {
        CREATE_ORDER, LOOKUP_ORDER, CHECK_CAPTURE, SEND_PROVIDER, CHECK_PROVIDER,
        START_REFUND, CHECK_REFUND, DONE, REVIEW
    }

    public record Claim(UUID paymentId, UUID token, Stage stage, int attempt) {}

    private final JdbcTemplate jdbc;

    public PaymentWork(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Claim> claim() {
        UUID token = UUID.randomUUID();
        return jdbc.query("""
                WITH due AS (
                    SELECT payment_id FROM payment_work
                    WHERE stage NOT IN ('DONE','REVIEW') AND run_at <= now()
                      AND (lease_until IS NULL OR lease_until <= now())
                    ORDER BY run_at, payment_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE payment_work w SET lease_token = ?, lease_until = now() + interval '2 minutes'
                FROM due WHERE w.payment_id = due.payment_id
                RETURNING w.payment_id, w.stage, w.attempt
                """, (row, index) -> new Claim(row.getObject(1, UUID.class), token,
                Stage.valueOf(row.getString(2)), row.getInt(3)), token).stream().findFirst();
    }

    public boolean lock(Claim claim) {
        return !jdbc.queryForList("""
                SELECT payment_id FROM payment_work WHERE payment_id = ? AND lease_token = ?
                    AND lease_until > clock_timestamp() FOR UPDATE
                """, UUID.class, claim.paymentId(), claim.token()).isEmpty();
    }

    public void checkpoint(Claim claim, Stage stage, Instant runAt) {
        jdbc.update("UPDATE payment_work SET stage = ?, run_at = ?, attempt = 0 WHERE payment_id = ? AND lease_token = ?",
                stage.name(), Timestamp.from(runAt), claim.paymentId(), claim.token());
    }

    public void release(Claim claim, Stage stage, Instant runAt, int attempt) {
        jdbc.update("""
                UPDATE payment_work SET stage = ?, run_at = ?, attempt = ?, lease_token = NULL, lease_until = NULL
                WHERE payment_id = ? AND lease_token = ?
                """, stage.name(), Timestamp.from(runAt), attempt, claim.paymentId(), claim.token());
    }

    public boolean reopenForFulfillment(UUID paymentId) {
        return jdbc.update("""
                UPDATE payment_work
                SET stage = 'SEND_PROVIDER', run_at = now(), attempt = 0, lease_token = NULL, lease_until = NULL
                WHERE payment_id = ? AND stage = 'DONE'
                """, paymentId) == 1;
    }

    public boolean triggerRefundFromDone(UUID paymentId) {
        return jdbc.update("""
                UPDATE payment_work
                SET stage = 'START_REFUND', run_at = now(), attempt = 0, lease_token = NULL, lease_until = NULL
                WHERE payment_id = ? AND stage = 'DONE'
                """, paymentId) == 1;
    }
}
