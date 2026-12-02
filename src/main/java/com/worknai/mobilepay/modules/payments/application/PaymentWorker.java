package com.worknai.mobilepay.modules.payments.application;

import static com.worknai.mobilepay.modules.payments.application.PaymentDecision.Effect.*;
import static com.worknai.mobilepay.modules.payments.infrastructure.PaymentWork.Stage.*;

import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentGateway;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentWork;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentWork.Claim;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentWork.Stage;
import com.worknai.mobilepay.modules.providers.application.FulfillmentProvider;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import com.worknai.mobilepay.modules.refunds.application.RefundWorkflow;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class PaymentWorker {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentWorker.class);
    private final MobilePayProperties config;
    private final PaymentWork work;
    private final PaymentStore store;
    private final PaymentProgress progress;
    private final PaymentGateway gateway;
    private final FulfillmentProvider provider;
    private final RefundWorkflow refunds;
    private final PayloadEncryption encryption;
    private final ObjectMapper mapper;
    private final ObjectProvider<GiftFulfillmentBridge> giftBridge;
    private final Clock clock;
    private final Semaphore slots;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    PaymentWorker(MobilePayProperties config, PaymentWork work, PaymentStore store, PaymentProgress progress,
                  PaymentGateway gateway, FulfillmentProvider provider, RefundWorkflow refunds,
                  PayloadEncryption encryption, ObjectMapper mapper, ObjectProvider<GiftFulfillmentBridge> giftBridge,
                  Clock clock) {
        this.config = config;
        this.work = work;
        this.store = store;
        this.progress = progress;
        this.gateway = gateway;
        this.provider = provider;
        this.refunds = refunds;
        this.encryption = encryption;
        this.mapper = mapper;
        this.giftBridge = giftBridge;
        this.clock = clock;
        this.slots = new Semaphore(config.worker().concurrency());
    }

    @Scheduled(fixedDelayString = "${mobilepay.worker.interval:1000}")
    public void dispatch() {
        if (!config.worker().enabled() || !config.moneyEnabled()) {
            return;
        }
        while (slots.tryAcquire()) {
            java.util.Optional<Claim> claimed;
            try {
                claimed = work.claim();
            } catch (RuntimeException exception) {
                slots.release();
                throw exception;
            }
            if (claimed.isEmpty()) {
                slots.release();
                return;
            }
            try {
                executor.submit(() -> {
                    try {
                        run(claimed.get());
                    } finally {
                        slots.release();
                    }
                });
            } catch (RuntimeException exception) {
                slots.release();
                throw exception;
            }
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(25, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ignored) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void run(Claim claim) {
        try {
            Payment payment = store.byId(claim.paymentId()).orElseThrow();
            PaymentDecision decision;
            try {
                decision = process(claim, payment);
            } catch (ProviderFailure failure) {
                decision = onFailure(claim, payment, failure);
            }
            if (decision != null) {
                progress.finish(claim, decision);
            }
        } catch (RuntimeException exception) {
            LOG.error("Payment work could not be committed. paymentId={} stage={} errorType={}",
                    claim.paymentId(), claim.stage(), exception.getClass().getSimpleName());
        }
    }

    private PaymentDecision process(Claim claim, Payment payment) {
        if (payment.orderId() != null && !payment.id().toString().equals(payment.orderId())
                && (claim.stage() == CHECK_CAPTURE || claim.stage() == CHECK_REFUND)) {
            return PaymentDecision.issue(REVIEW, 0, NONE, "PREVIOUS_GATEWAY_RECONCILIATION_REQUIRED");
        }
        return switch (claim.stage()) {
            case CREATE_ORDER -> createOrder(claim, payment);
            case LOOKUP_ORDER -> lookupOrder(payment);
            case CHECK_CAPTURE -> checkCapture(claim, payment);
            case SEND_PROVIDER -> sendProvider(claim, payment);
            case CHECK_PROVIDER -> checkProvider(claim, payment);
            case START_REFUND -> PaymentDecision.change(CHECK_REFUND, 0, REFUND_OPEN, null);
            case CHECK_REFUND -> checkRefund(claim, payment);
            case DONE, REVIEW -> throw new IllegalStateException("Payment job is inactive");
        };
    }

    private PaymentDecision createOrder(Claim claim, Payment payment) {
        if (expired(payment)) {
            return PaymentDecision.change(DONE, 0, CHECKOUT_EXPIRED, null);
        }
        ServiceKind fulfillmentKind = fulfillmentKind(payment);
        if (!fulfillmentKind.isBill()) {
            try {
                if (!provider.canRecharge(fulfillmentKind, payment.amountMinor(), target(payment).path("operator").asInt())) {
                    return PaymentDecision.change(DONE, 0, CHECKOUT_REJECTED, null);
                }
            } catch (ProviderFailure failure) {
                if ("OPERATOR_NOT_FOUND".equals(failure.getMessage()) || "OPERATOR_UNAVAILABLE".equals(failure.getMessage())) {
                    return PaymentDecision.change(DONE, 0, CHECKOUT_REJECTED, null);
                }
                return bounded(claim, CREATE_ORDER, NONE, "RECHARGE_PREFLIGHT_UNAVAILABLE", 12);
            }
        }
        if (!progress.checkpoint(claim, LOOKUP_ORDER, 20)) {
            return null;
        }
        return ready(payment, gateway.createOrder(payment));
    }

    private PaymentDecision lookupOrder(Payment payment) {
        try {
            return ready(payment, gateway.order(payment.id()));
        } catch (ProviderFailure failure) {
            if (!failure.notFound()) throw failure;
            if (expired(payment)) return PaymentDecision.change(DONE, 0, CHECKOUT_EXPIRED, null);
            return ready(payment, gateway.createOrder(payment));
        }
    }

    private PaymentDecision ready(Payment payment, JsonNode order) {
        return PaymentDecision.change(CHECK_CAPTURE, 15, ORDER_READY, PaymentVerification.order(order, payment));
    }

    private PaymentDecision checkCapture(Claim claim, Payment payment) {
        JsonNode items = gateway.paymentsForOrder(payment.orderId());
        if (!items.isArray()) {
            throw ProviderHttp.invalidResponse();
        }
        var captures = new LinkedHashSet<String>();
        for (JsonNode candidate : items) {
            String status = candidate.path("payment_status").asString("");
            if ("SUCCESS".equals(status)) {
                if (!PaymentVerification.captured(candidate, payment)) {
                    return PaymentDecision.issue(REVIEW, 0, NONE, "CAPTURE_MISMATCH");
                }
                captures.add(candidate.path("cf_payment_id").asString());
            }
        }
        if (captures.size() > 1) {
            return PaymentDecision.issue(REVIEW, 0, NONE, "DUPLICATE_CAPTURE");
        }
        if (captures.size() == 1) {
            JsonNode verified = gateway.payment(payment.orderId(), captures.getFirst());
            if (!PaymentVerification.captured(verified, payment) || !captures.getFirst().equals(verified.path("cf_payment_id").asString())) {
                return PaymentDecision.issue(REVIEW, 0, NONE, "CAPTURE_MISMATCH");
            }
            JsonNode order = gateway.order(payment.id());
            PaymentVerification.order(order, payment);
            if (!"PAID".equals(order.path("order_status").asString())) {
                throw ProviderHttp.invalidResponse();
            }
            JsonNode refunds = gateway.refundsForOrder(payment.orderId());
            if (!refunds.isArray()) throw ProviderHttp.invalidResponse();
            for (JsonNode refund : refunds) {
                if (!payment.orderId().equals(refund.path("order_id").asString())) throw ProviderHttp.invalidResponse();
                String status = refund.path("refund_status").asString("");
                if (!"CANCELLED".equals(status) && !"FAILED".equals(status)) {
                    return PaymentDecision.issue(REVIEW, 0, NONE, "UNEXPECTED_GATEWAY_REFUND");
                }
            }
            if (payment.status() == PaymentStatus.EXPIRED || expired(payment)) {
                return PaymentDecision.change(START_REFUND, 0, CAPTURED_AFTER_EXPIRY, captures.getFirst());
            }
            return PaymentDecision.change(payment.kind().isGift() ? DONE : SEND_PROVIDER, 0, CAPTURED, captures.getFirst());
        }
        boolean deadlinePassed = expired(payment);
        boolean closePolling = clock.instant().isAfter(payment.checkoutExpiresAt().plus(Duration.ofDays(2)));
        long delay = deadlinePassed ? 600 : Math.min(180, 30L << Math.min(claim.attempt(), 3));
        return PaymentDecision.change(closePolling ? DONE : CHECK_CAPTURE, delay + jitter(payment),
                deadlinePassed && payment.status() != PaymentStatus.EXPIRED ? CHECKOUT_EXPIRED : NONE, null);
    }

    private PaymentDecision sendProvider(Claim claim, Payment payment) {
        if (payment.kind().isGift()) {
            var bridge = giftBridge.getIfAvailable();
            if (bridge == null || !bridge.isClaimedForFulfillment(payment)) {
                return PaymentDecision.change(DONE, 0, NONE, null);
            }
        } else if (expired(payment)) {
            return PaymentDecision.issue(START_REFUND, 0, FAILED, "CHECKOUT_EXPIRED_BEFORE_SUBMISSION");
        }
        ServiceKind fulfillmentKind = fulfillmentKind(payment);
        JsonNode target = target(payment);
        long delay = pollDelay(fulfillmentKind);
        if (!progress.checkpoint(claim, CHECK_PROVIDER, delay)) {
            return null;
        }
        return providerResult(payment, fulfillmentKind, target, provider.submit(fulfillmentKind, payment.amountMinor(),
                payment.clientReference(), target), true);
    }

    private PaymentDecision checkProvider(Claim claim, Payment payment) {
        ServiceKind fulfillmentKind = fulfillmentKind(payment);
        if (payment.providerReference() == null) {
            JsonNode data = provider.byClientReference(fulfillmentKind, payment.clientReference());
            String reference = PaymentVerification.providerReference(data, payment);
            return PaymentDecision.change(CHECK_PROVIDER, 4, PROVIDER_REFERENCE, reference);
        }
        PaymentDecision result = providerResult(payment, fulfillmentKind, target(payment),
                provider.byReference(fulfillmentKind, payment.providerReference()), false);
        if (result.stage() == CHECK_PROVIDER && claim.attempt() >= 240) {
            return PaymentDecision.issue(REVIEW, 0, NONE, "PROVIDER_OUTCOME_UNKNOWN");
        }
        return result;
    }

    private PaymentDecision providerResult(Payment payment, ServiceKind fulfillmentKind, JsonNode target,
                                           JsonNode data, boolean submitted) {
        String reference = PaymentVerification.providerReference(data, payment);
        if (submitted && data.path("duplicate").asBoolean(false)) {
            return PaymentDecision.change(CHECK_PROVIDER, pollDelay(fulfillmentKind), PROVIDER_REFERENCE, reference);
        }
        if (!PaymentVerification.recipientAndAmount(data, payment, target, fulfillmentKind)) {
            if (submitted) {
                return PaymentDecision.change(CHECK_PROVIDER, pollDelay(fulfillmentKind), PROVIDER_REFERENCE, reference);
            }
            throw ProviderHttp.invalidResponse();
        }
        String status = data.path("status").asString("");
        boolean refunded = data.path("refunded").asBoolean(false);
        if (payment.status() == PaymentStatus.SUCCESS && !"SUCCESS".equals(status)
                && !("REFUNDED".equals(status) && refunded)) {
            return PaymentDecision.issue(REVIEW, 0, NONE, "PROVIDER_OUTCOME_UNKNOWN");
        }
        return switch (status) {
            case "SUCCESS" -> {
                String network = PaymentVerification.networkReference(data.path(fulfillmentKind.isBill() ? "bbps_txn_id" : "operator_ref"));
                long debit = providerDebit(payment, fulfillmentKind, data);
                if (refunded || network == null) {
                    throw ProviderHttp.invalidResponse();
                }
                yield new PaymentDecision(DONE, 0, FULFILLED, reference, network, debit, null);
            }
            case "PENDING" -> PaymentDecision.change(CHECK_PROVIDER, pollDelay(fulfillmentKind, payment),
                    PROVIDER_PENDING, reference);
            case "FAILED" -> refunded
                    ? new PaymentDecision(START_REFUND, 0, FAILED, reference, null, providerDebit(payment, fulfillmentKind, data), null)
                    : PaymentDecision.change(CHECK_PROVIDER, 45, PROVIDER_PENDING, reference);
            case "REFUNDED" -> refunded
                    ? new PaymentDecision(START_REFUND, 0, REVERSED, reference, null, providerDebit(payment, fulfillmentKind, data), null)
                    : PaymentDecision.change(CHECK_PROVIDER, 45, PROVIDER_PENDING, reference);
            default -> throw ProviderHttp.invalidResponse();
        };
    }

    private long providerDebit(Payment payment, ServiceKind fulfillmentKind, JsonNode data) {
        long debit = fulfillmentKind.isBill() ? payment.amountMinor() : PaymentVerification.minor(data.path("total_debit"));
        if (debit <= 0 || payment.providerDebitMinor() != null && payment.providerDebitMinor() != debit) {
            throw ProviderHttp.invalidResponse();
        }
        return debit;
    }

    private PaymentDecision checkRefund(Claim claim, Payment payment) {
        var result = refunds.verifyOrCreate(payment);
        if (result.processed()) {
            return PaymentDecision.change(DONE, 0, REFUND_FINISHED, result.id());
        }
        if (result.failed() || claim.attempt() >= 240) {
            return new PaymentDecision(REVIEW, 0, REFUND_OPEN, result.id(), null, null, "REFUND_OUTCOME_UNKNOWN");
        }
        return PaymentDecision.change(CHECK_REFUND, 90, REFUND_OPEN, result.id());
    }

    private PaymentDecision onFailure(Claim claim, Payment payment, ProviderFailure failure) {
        return switch (claim.stage()) {
            case CREATE_ORDER -> failure.unsent() ? PaymentDecision.next(CREATE_ORDER, 8)
                    : PaymentDecision.issue(LOOKUP_ORDER, 20, NONE, "ORDER_OUTCOME_UNKNOWN");
            case LOOKUP_ORDER -> bounded(claim, LOOKUP_ORDER, NONE, "ORDER_OUTCOME_UNKNOWN", 12);
            case CHECK_CAPTURE -> bounded(claim, CHECK_CAPTURE, NONE, "GATEWAY_CAPTURE_UNVERIFIED", 240);
            case SEND_PROVIDER -> {
                if (failure.unsent()) {
                    yield PaymentDecision.next(SEND_PROVIDER, 5 + jitter(payment));
                }
                if (failure instanceof FulfillmentProvider.NotDebited) {
                    yield PaymentDecision.issue(START_REFUND, 0, FAILED, failure.getMessage());
                }
                yield PaymentDecision.issue(CHECK_PROVIDER, pollDelay(fulfillmentKind(payment)), PROVIDER_UNKNOWN, "PROVIDER_OUTCOME_UNKNOWN");
            }
            case CHECK_PROVIDER -> bounded(claim, CHECK_PROVIDER,
                    payment.status() == PaymentStatus.PROCESSING ? PROVIDER_UNKNOWN : NONE, "PROVIDER_OUTCOME_UNKNOWN", 240);
            case CHECK_REFUND -> bounded(claim, CHECK_REFUND, NONE, "REFUND_OUTCOME_UNKNOWN",
                    payment.refundId() == null ? 12 : 240);
            default -> throw new IllegalStateException("Unexpected payment stage");
        };
    }

    private PaymentDecision bounded(Claim claim, Stage stage, PaymentDecision.Effect effect, String issue, int max) {
        if (claim.attempt() >= max) {
            return PaymentDecision.issue(REVIEW, 0, effect, issue);
        }
        long delay = Math.min(600, 15L << Math.min(claim.attempt(), 6));
        return PaymentDecision.issue(stage, delay, effect, issue);
    }

    private boolean expired(Payment payment) {
        return !payment.checkoutExpiresAt().isAfter(clock.instant());
    }

    private ServiceKind fulfillmentKind(Payment payment) {
        if (!payment.kind().isGift()) {
            return payment.kind();
        }
        var bridge = giftBridge.getIfAvailable();
        return bridge == null ? ServiceKind.PREPAID : bridge.fulfillmentServiceKind(payment);
    }

    private long pollDelay(ServiceKind kind) {
        return kind.isBill() ? 120 : 35;
    }

    private long pollDelay(ServiceKind kind, Payment payment) {
        return pollDelay(kind) + jitter(payment);
    }

    private long jitter(Payment payment) {
        return Math.floorMod(payment.id().hashCode(), 7);
    }

    private JsonNode target(Payment payment) {
        return payment.encryptedTarget() == null ? null
                : mapper.readTree(encryption.decrypt(payment.encryptionContext(), payment.encryptedTarget()));
    }
}
