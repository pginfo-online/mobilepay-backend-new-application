package com.worknai.mobilepay.modules.payments.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
public class PaymentSignals {
    private final JdbcTemplate jdbc;
    private final PaymentStore store;
    private final AuditLog audit;

    public PaymentSignals(JdbcTemplate jdbc, PaymentStore store, AuditLog audit) {
        this.jdbc = jdbc;
        this.store = store;
        this.audit = audit;
    }

    @Transactional
    public void captureWebhook(String delivery, String orderId) {
        if (remember("CASHFREE", delivery)) {
            store.byOrder(orderId).ifPresent(payment -> wakeCapture(payment.id()));
        }
    }

    @Transactional
    public void captureHint(UUID id) {
        wakeCapture(id);
    }

    @Transactional
    public void providerWebhook(String delivery, UUID id, boolean bill, String providerReference) {
        if (!remember("PAYONCLICK", delivery)) {
            return;
        }
        store.byId(id).filter(payment -> payment.kind().isBill() == bill
                && (payment.providerReference() == null || payment.providerReference().equals(providerReference)))
                .ifPresent(payment -> {
                    if (payment.status() == PaymentStatus.SUCCESS || payment.status() == PaymentStatus.UNKNOWN_PROVIDER
                            || payment.status() == PaymentStatus.PENDING_PROVIDER || payment.status() == PaymentStatus.PROCESSING) {
                        if (jdbc.update("""
                                UPDATE payment_work SET stage = 'CHECK_PROVIDER', run_at = now(), attempt = 0
                                WHERE payment_id = ? AND stage IN ('DONE','REVIEW') AND lease_token IS NULL
                                """, id) == 1) {
                            signal(id);
                        }
                    }
                });
    }

    @Transactional
    public void replayRead(UUID actor, UUID paymentId) {
        var payment = store.byId(paymentId).orElseThrow(ApiException::missing);
        String stage = switch (payment.status()) {
            case CREATED -> "LOOKUP_ORDER";
            case PENDING_PAYMENT, EXPIRED -> payment.orderId() == null ? "LOOKUP_ORDER" : "CHECK_CAPTURE";
            case PROCESSING, PENDING_PROVIDER, UNKNOWN_PROVIDER, SUCCESS -> "CHECK_PROVIDER";
            case REFUND_PENDING -> payment.refundId() == null ? null : "CHECK_REFUND";
            default -> null;
        };
        if (stage == null || jdbc.update("""
                UPDATE payment_work AS w SET stage = ?, run_at = now(), attempt = 0
                FROM payment AS p
                WHERE w.payment_id = ? AND p.id = w.payment_id AND w.stage = 'REVIEW' AND w.lease_token IS NULL
                  AND p.status = ? AND p.order_id IS NOT DISTINCT FROM ? AND p.refund_id IS NOT DISTINCT FROM ?
                """, stage, paymentId, payment.status().name(), payment.orderId(), payment.refundId()) != 1) {
            throw ApiException.conflict("READ_REPLAY_UNAVAILABLE");
        }
        audit.recordStaff(actor, paymentId, "RECONCILIATION_READ_REPLAYED");
        signal(paymentId);
    }

    @Transactional
    public void dispute(JsonNode data) {
        var dispute = data.path("dispute");
        var order = data.path("order_details");
        if (!"INR".equals(dispute.path("dispute_amount_currency").asString())
                || !dispute.path("dispute_id").asString("").matches("[0-9]{1,32}")) {
            throw ApiException.invalid("INVALID_DISPUTE");
        }
        jdbc.update("""
                INSERT INTO cashfree_dispute (id, order_id, capture_id, amount_minor, status, phase, reason,
                    created_at, updated_at, respond_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz, NULLIF(?, '')::timestamptz)
                ON CONFLICT (id) DO UPDATE SET status = excluded.status, phase = excluded.phase,
                    reason = excluded.reason, updated_at = excluded.updated_at, respond_by = excluded.respond_by
                WHERE excluded.updated_at > cashfree_dispute.updated_at
                  AND excluded.order_id = cashfree_dispute.order_id AND excluded.capture_id = cashfree_dispute.capture_id
                """, dispute.path("dispute_id").asString(), order.path("order_id").asString(),
                order.path("cf_payment_id").asString(), PaymentVerification.minor(dispute.path("dispute_amount")),
                dispute.path("dispute_status").asString(), dispute.path("dispute_type").asString(),
                dispute.path("reason_code").asString(), dispute.path("created_at").asString(),
                dispute.path("updated_at").asString(), dispute.path("respond_by").asString(""));
    }

    private boolean remember(String source, String delivery) {
        return jdbc.update("INSERT INTO webhook_delivery (source, delivery_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                source, delivery) == 1;
    }

    private void wakeCapture(UUID payment) {
        if (jdbc.update("""
                UPDATE payment_work AS w SET stage = 'CHECK_CAPTURE', run_at = now()
                FROM payment AS p
                WHERE p.id = w.payment_id AND p.id = ? AND p.order_id IS NOT NULL
                  AND p.status IN ('PENDING_PAYMENT','EXPIRED')
                  AND w.stage IN ('CHECK_CAPTURE','DONE') AND w.lease_token IS NULL
                  AND (w.stage = 'DONE' OR w.run_at > now())
                """, payment) == 1) {
            signal(payment);
        }
    }

    private void signal(UUID id) {
        jdbc.update("INSERT INTO outbox_event (payment_id, event_type) VALUES (?, 'WORK_AVAILABLE')", id);
    }
}
