package com.worknai.mobilepay.modules.payments.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.notifications.application.PaymentNotifications;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentWork;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentWork.Claim;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentWork.Stage;
import com.worknai.mobilepay.modules.reconciliation.application.ReconciliationIssues;
import com.worknai.mobilepay.modules.reporting.application.Receipts;
import com.worknai.mobilepay.modules.wallet.application.OrderWallet;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentProgress {
    private final JdbcTemplate jdbc;
    private final PaymentStore store;
    private final PaymentWork work;
    private final OrderWallet wallet;
    private final AuditLog audit;
    private final ReconciliationIssues reconciliation;
    private final MeterRegistry meters;
    private final Receipts receipts;
    private final PaymentNotifications notifications;
    private final ObjectProvider<GiftFulfillmentBridge> giftBridge;
    private final Clock clock;

    PaymentProgress(JdbcTemplate jdbc, PaymentStore store, PaymentWork work, OrderWallet wallet, AuditLog audit,
                    ReconciliationIssues reconciliation, MeterRegistry meters, Clock clock, Receipts receipts,
                    PaymentNotifications notifications, ObjectProvider<GiftFulfillmentBridge> giftBridge) {
        this.jdbc = jdbc;
        this.store = store;
        this.work = work;
        this.wallet = wallet;
        this.audit = audit;
        this.reconciliation = reconciliation;
        this.meters = meters;
        this.receipts = receipts;
        this.notifications = notifications;
        this.giftBridge = giftBridge;
        this.clock = clock;
    }

    @Transactional
    public boolean checkpoint(Claim claim, Stage stage, long delay) {
        if (!work.lock(claim)) {
            return false;
        }
        if (claim.stage() == Stage.SEND_PROVIDER) {
            change(claim.paymentId(), PaymentStatus.PROCESSING);
        }
        work.checkpoint(claim, stage, clock.instant().plusSeconds(delay));
        return true;
    }

    @Transactional
    public void finish(Claim claim, PaymentDecision decision) {
        if (!work.lock(claim)) {
            return;
        }
        Payment payment = store.byId(claim.paymentId()).orElseThrow();
        UUID id = payment.id();
        switch (decision.effect()) {
            case NONE -> {}
            case ORDER_READY -> {
                jdbc.update("UPDATE payment SET order_id = ? WHERE id = ?", decision.reference(), id);
                reconciliation.resolve(id, "ORDER_OUTCOME_UNKNOWN");
                reconciliation.resolve(id, "RECHARGE_PREFLIGHT_UNAVAILABLE");
                change(id, PaymentStatus.PENDING_PAYMENT);
            }
            case CHECKOUT_EXPIRED -> {
                reconciliation.resolve(id, "RECHARGE_PREFLIGHT_UNAVAILABLE");
                change(id, PaymentStatus.EXPIRED);
                clearTarget(id);
            }
            case CHECKOUT_REJECTED -> {
                reconciliation.resolve(id, "RECHARGE_PREFLIGHT_UNAVAILABLE");
                clearTarget(id);
                change(id, PaymentStatus.REJECTED);
            }
            case CAPTURED, CAPTURED_AFTER_EXPIRY -> {
                jdbc.update("UPDATE payment SET capture_id = ? WHERE id = ?", decision.reference(), id);
                wallet.reserve(id, payment.amountMinor());
                reconciliation.resolve(id, "GATEWAY_CAPTURE_UNVERIFIED");
                if (decision.effect() == PaymentDecision.Effect.CAPTURED_AFTER_EXPIRY) clearTarget(id);
                change(id, decision.effect() == PaymentDecision.Effect.CAPTURED ? PaymentStatus.FUNDED : PaymentStatus.REFUND_PENDING);
            }
            case PROVIDER_REFERENCE -> providerReference(id, decision.reference());
            case PROVIDER_PENDING -> {
                providerReference(id, decision.reference());
                change(id, PaymentStatus.PENDING_PROVIDER);
            }
            case PROVIDER_UNKNOWN -> change(id, PaymentStatus.UNKNOWN_PROVIDER);
            case FULFILLED -> {
                providerReference(id, decision.reference());
                if (payment.status() != PaymentStatus.SUCCESS) {
                    jdbc.update("UPDATE payment SET network_reference = ?, provider_debit_minor = ? WHERE id = ?",
                            decision.network(), decision.providerDebit(), id);
                    wallet.settle(id, payment.amountMinor(), decision.providerDebit());
                    change(id, PaymentStatus.SUCCESS);
                    receipts.archive(store.byId(id).orElseThrow());
                }
                clearTarget(id);
                reconciliation.resolve(id, "PROVIDER_OUTCOME_UNKNOWN");
            }
            case FAILED -> {
                providerReference(id, decision.reference());
                recordReturnedDebit(id, decision.providerDebit());
                clearTarget(id);
                change(id, PaymentStatus.FAILED);
                reconciliation.resolve(id, "PROVIDER_OUTCOME_UNKNOWN");
            }
            case REVERSED -> {
                providerReference(id, decision.reference());
                if (payment.status() == PaymentStatus.SUCCESS) {
                    wallet.reverse(id, payment.amountMinor(), payment.providerDebitMinor());
                } else {
                    recordReturnedDebit(id, decision.providerDebit());
                }
                clearTarget(id);
                change(id, PaymentStatus.REVERSED);
                reconciliation.resolve(id, "PROVIDER_OUTCOME_UNKNOWN");
            }
            case REFUND_OPEN -> {
                jdbc.update("UPDATE payment SET refund_id = coalesce(?, refund_id) WHERE id = ?", decision.reference(), id);
                if (payment.status() != PaymentStatus.REFUND_PENDING) {
                    change(id, PaymentStatus.REFUND_PENDING);
                }
            }
            case REFUND_FINISHED -> {
                jdbc.update("UPDATE payment SET refund_id = ? WHERE id = ?", decision.reference(), id);
                wallet.refund(id, payment.amountMinor());
                change(id, PaymentStatus.REFUNDED);
                reconciliation.resolve(id, "REFUND_OUTCOME_UNKNOWN");
            }
        }
        if (decision.issue() != null) {
            reconciliation.open(id, decision.issue());
            jdbc.update("UPDATE payment SET last_issue = ? WHERE id = ?", decision.issue(), id);
        }
        int attempt = claim.stage() == decision.stage() ? Math.min(claim.attempt() + 1, 1_000_000) : 0;
        work.release(claim, decision.stage(), clock.instant().plusSeconds(decision.delaySeconds()), attempt);
    }

    private void recordReturnedDebit(UUID id, Long amount) {
        if (amount != null) {
            jdbc.update("UPDATE payment SET provider_debit_minor = ? WHERE id = ?", amount, id);
            wallet.recordReturnedDebit(id, amount);
        }
    }

    private void clearTarget(UUID id) {
        jdbc.update("UPDATE payment SET encrypted_target = NULL WHERE id = ?", id);
    }

    private void providerReference(UUID id, String reference) {
        if (reference != null) {
            jdbc.update("UPDATE payment SET provider_reference = ? WHERE id = ?", reference, id);
        }
    }

    private void change(UUID id, PaymentStatus status) {
        if (jdbc.update("UPDATE payment SET status = ?, updated_at = now() WHERE id = ? AND status <> ?",
                status.name(), id, status.name()) == 1) {
            Long event = jdbc.queryForObject("INSERT INTO outbox_event (payment_id, event_type) VALUES (?, ?) RETURNING id",
                    Long.class, id, status.name());
            notifications.enqueue(event, id, status.name());
            audit.record(null, id, "PAYMENT_" + status.name());
            meters.counter("mobilepay.payment.transition", "status", status.name()).increment();
            var bridge = giftBridge.getIfAvailable();
            if (bridge != null) {
                store.byId(id).filter(p -> p.kind().isGift()).ifPresent(payment -> {
                    if (status == PaymentStatus.FUNDED) {
                        bridge.onPaymentFunded(payment);
                    } else {
                        bridge.onPaymentStatusChanged(payment, status);
                    }
                });
            }
        }
    }

    @Transactional
    public void initiateGiftRefund(UUID paymentId, String issue) {
        Payment payment = store.byId(paymentId).orElseThrow();
        if (!payment.kind().isGift() || payment.status() != PaymentStatus.FUNDED || !work.triggerRefundFromDone(paymentId)) {
            throw ApiException.conflict("GIFT_REFUND_UNAVAILABLE");
        }
        jdbc.update("UPDATE payment SET last_issue = ? WHERE id = ?", issue, paymentId);
        clearTarget(paymentId);
        if (jdbc.update("UPDATE payment SET status = 'FAILED', updated_at = now() WHERE id = ? AND status = 'FUNDED'",
                paymentId) == 1) {
            Long event = jdbc.queryForObject("INSERT INTO outbox_event (payment_id, event_type) VALUES (?, 'FAILED') RETURNING id",
                    Long.class, paymentId);
            notifications.enqueue(event, paymentId, "FAILED");
            audit.record(null, paymentId, "PAYMENT_FAILED");
            meters.counter("mobilepay.payment.transition", "status", "FAILED").increment();
        }
        jdbc.update("INSERT INTO outbox_event (payment_id, event_type) VALUES (?, 'WORK_AVAILABLE')", paymentId);
    }

    @Transactional
    public void wakeGiftFulfillment(UUID paymentId) {
        if (!work.reopenForFulfillment(paymentId)) {
            throw ApiException.conflict("GIFT_FULFILLMENT_UNAVAILABLE");
        }
        jdbc.update("INSERT INTO outbox_event (payment_id, event_type) VALUES (?, 'WORK_AVAILABLE')", paymentId);
    }
}
