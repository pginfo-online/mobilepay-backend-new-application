package com.worknai.mobilepay.modules.gifts.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.config.GiftProperties;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.gifts.domain.GiftCategoryHandler;
import com.worknai.mobilepay.modules.gifts.domain.GiftOrder;
import com.worknai.mobilepay.modules.gifts.domain.GiftStatus;
import com.worknai.mobilepay.modules.gifts.domain.GiftView;
import com.worknai.mobilepay.modules.gifts.domain.PublicGiftView;
import com.worknai.mobilepay.modules.gifts.infrastructure.GiftStore;
import com.worknai.mobilepay.modules.payments.application.GiftFulfillmentBridge;
import com.worknai.mobilepay.modules.payments.application.PaymentOrders;
import com.worknai.mobilepay.modules.payments.application.PaymentProgress;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import com.worknai.mobilepay.modules.users.persistence.CustomerProfile;
import com.worknai.mobilepay.modules.users.persistence.Profiles;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

@Service
public class GiftService implements GiftFulfillmentBridge {
    private static final String CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final GiftStore store;
    private final GiftCategoryRegistry registry;
    private final PaymentOrders orders;
    private final PaymentStore paymentStore;
    private final PaymentProgress paymentProgress;
    private final Profiles profiles;
    private final PayloadEncryption encryption;
    private final MetaWhatsAppClient whatsapp;
    private final AuditLog audit;
    private final RateLimits limits;
    private final GiftProperties properties;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public GiftService(GiftStore store, GiftCategoryRegistry registry, PaymentOrders orders,
                       PaymentStore paymentStore, PaymentProgress paymentProgress, Profiles profiles,
                       PayloadEncryption encryption, MetaWhatsAppClient whatsapp, AuditLog audit,
                       RateLimits limits, GiftProperties properties, JdbcTemplate jdbc,
                       ObjectMapper mapper, Clock clock, TransactionTemplate transactions) {
        this.store = store;
        this.registry = registry;
        this.orders = orders;
        this.paymentStore = paymentStore;
        this.paymentProgress = paymentProgress;
        this.profiles = profiles;
        this.encryption = encryption;
        this.whatsapp = whatsapp;
        this.audit = audit;
        this.limits = limits;
        this.properties = properties;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
        this.transactions = transactions;
    }

    public List<com.worknai.mobilepay.modules.gifts.domain.GiftCategoryMeta> categories() {
        return registry.listAll();
    }

    public GiftView create(UUID senderId, String idempotencyKey, CreateRequest request) {
        if (!properties.enabled()) {
            throw ApiException.unavailable("GIFT_ME_UNAVAILABLE");
        }
        orders.requireEnabled();

        String category = request.category().strip().toUpperCase(Locale.ROOT);
        GiftCategoryHandler handler = registry.requireActive(category);
        String recipientPhone = Inputs.canonicalIndianPhone(request.recipientPhone());
        String recipientName = request.recipientName().strip();
        String occasion = request.occasion() == null || request.occasion().isBlank() ? null : request.occasion().strip();
        String personalMessage = request.message() == null || request.message().isBlank() ? null : request.message().strip();

        var enrichedPayload = mapper.createObjectNode();
        if (request.payload() != null && request.payload().isObject()) {
            enrichedPayload.setAll((tools.jackson.databind.node.ObjectNode) request.payload());
        }
        enrichedPayload.put("number", Inputs.localIndianPhone(recipientPhone));

        Map<String, Object> requestFields = Map.of(
                "category", category,
                "recipientPhone", recipientPhone,
                "recipientName", recipientName,
                "occasion", occasion == null ? "" : occasion,
                "message", personalMessage == null ? "" : personalMessage,
                "payload", enrichedPayload
        );
        var stableFields = new java.util.TreeMap<>(requestFields);
        stableFields.put("payload", mapper.convertValue(enrichedPayload, MAP_TYPE));
        String hash = Crypto.sha256(mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .writeValueAsBytes(new Object[]{ServiceKind.GIFT.name(), 0L, stableFields}));

        Optional<Payment> replayed = paymentStore.byKey(senderId, idempotencyKey);
        if (replayed.isPresent()) {
            if (!Crypto.equalsSecret(replayed.get().requestHash(), hash)
                    && !Crypto.equalsSecret(replayed.get().requestHash(), orders.requestHash(ServiceKind.GIFT, 0L, requestFields))) {
                throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED");
            }
            GiftOrder existingGift = store.byPaymentId(replayed.get().id()).orElseThrow(ApiException::missing);
            return toView(existingGift, replayed.get(), senderId, customerPhone(senderId));
        }

        limits.count("gift-create", senderId.toString(), 20, 3_600_000);
        GiftCategoryHandler.ValidatedGift validated = handler.validateAndBuild(enrichedPayload);
        return transactions.execute(transaction -> {
            Payment payment = orders.create(
                    senderId, ServiceKind.GIFT, idempotencyKey, hash,
                    validated.amountMinor(), validated.paymentTarget(), null, null
            );

            Optional<GiftOrder> alreadyCreated = store.byPaymentId(payment.id());
            if (alreadyCreated.isPresent()) {
                return toView(alreadyCreated.get(), payment, senderId, customerPhone(senderId));
            }

            CustomerProfile sender = profiles.findById(senderId).orElseThrow(ApiException::missing);
            String senderName = sender.displayName() == null || sender.displayName().isBlank()
                    || "MobilePay customer".equalsIgnoreCase(sender.displayName().strip())
                    ? "A MobilePay friend"
                    : sender.displayName().strip();

            UUID giftId = UUID.randomUUID();
            byte[] encryptedMsg = personalMessage == null
                    ? null
                    : encryption.encrypt("gift:" + giftId + ":msg", personalMessage.getBytes(StandardCharsets.UTF_8));
            byte[] encryptedDetails = encryption.encrypt("gift:" + giftId + ":details",
                    mapper.writeValueAsBytes(validated.encryptedDetails()));
            String summaryJson = mapper.writeValueAsString(validated.publicSummary());
            Instant initialExpiry = clock.instant().plus(Duration.ofHours(properties.claimTtlHours()));

            insertWithUniqueCode(
                    giftId, category, senderId, senderName, recipientPhone, recipientName,
                    occasion, encryptedMsg, encryptedDetails, summaryJson,
                    validated.amountMinor(), payment.id(), initialExpiry
            );

            store.recordEvent(giftId, senderId, "GIFT_CREATED", "Payment initiated for " + category);
            audit.record(senderId, giftId, "GIFT_CREATED");

            GiftOrder created = store.byId(giftId).orElseThrow();
            return toView(created, payment, senderId, sender.phone());
        });
    }

    private void insertWithUniqueCode(UUID giftId, String category, UUID senderId, String senderName,
                                        String recipientPhone, String recipientName, String occasion,
                                        byte[] encryptedMsg, byte[] encryptedDetails, String summaryJson,
                                        long amountMinor, UUID paymentId, Instant expiresAt) {
        for (int attempt = 0; attempt < 5; attempt++) {
            String code = generateGiftCode();
            if (store.insert(giftId, code, category, senderId, senderName, recipientPhone, recipientName,
                    occasion, encryptedMsg, encryptedDetails, summaryJson, amountMinor, paymentId, expiresAt)) {
                return;
            }
        }
        throw new IllegalStateException("Could not generate unique gift code");
    }

    public GiftView get(UUID viewerId, String idOrCode) {
        String viewerPhone = customerPhone(viewerId);
        GiftOrder gift = findByIdOrCode(idOrCode).orElseThrow(ApiException::missing);
        Payment payment = paymentStore.byId(gift.paymentId()).orElseThrow(ApiException::missing);
        if (!canView(gift, payment, viewerId, viewerPhone)) {
            throw ApiException.missing();
        }
        return toView(gift, payment, viewerId, viewerPhone);
    }

    public PublicGiftView publicPreview(String code) {
        String normalized = normalizeCode(code);
        GiftOrder gift = store.byCode(normalized).orElseThrow(ApiException::missing);
        if (gift.status() == GiftStatus.PAYMENT_PENDING || paymentStore.byId(gift.paymentId())
                .filter(payment -> payment.captureId() != null).isEmpty()) {
            throw ApiException.missing();
        }
        var meta = registry.metadata(gift.category());
        return new PublicGiftView(
                gift.giftCode(),
                gift.category(),
                meta.displayName(),
                "A MobilePay friend",
                "Gift recipient",
                Inputs.maskIndianPhone(gift.recipientPhone()),
                null,
                null,
                gift.amountMinor(),
                "INR",
                gift.status(),
                Map.of(),
                gift.expiresAt(),
                gift.createdAt()
        );
    }

    public GiftPage sent(UUID ownerId, String cursor, int limit) {
        Cursor after = Cursor.decode(cursor);
        var items = store.sentBy(ownerId, after.createdAt(), after.id(), limit + 1);
        String next = items.size() > limit ? Cursor.encode(items.get(limit - 1)) : null;
        String phone = customerPhone(ownerId);
        var page = items.stream().limit(limit).toList();
        var payments = paymentStore.byIds(page.stream().map(GiftOrder::paymentId).toList());
        var views = page.stream().map(g -> toView(g, payments.get(g.paymentId()), ownerId, phone)).toList();
        return new GiftPage(views, next);
    }

    public ReceivedPage received(UUID ownerId, String cursor, int limit) {
        String phone = customerPhone(ownerId);
        Cursor after = Cursor.decode(cursor);
        var items = store.receivedBy(ownerId, phone, after.createdAt(), after.id(), limit + 1);
        String next = items.size() > limit ? Cursor.encode(items.get(limit - 1)) : null;
        var page = items.stream().limit(limit).toList();
        var claimable = cursor == null ? store.claimableForPhone(phone) : List.<GiftOrder>of();
        var payments = paymentStore.byIds(Stream.concat(page.stream(), claimable.stream()).map(GiftOrder::paymentId).distinct().toList());
        var views = page.stream().map(g -> toView(g, payments.get(g.paymentId()), ownerId, phone)).toList();
        var pending = claimable.stream().map(g -> toView(g, payments.get(g.paymentId()), ownerId, phone)).toList();
        return new ReceivedPage(views, pending, next);
    }

    @Transactional
    public GiftView claim(UUID recipientId, String code, String idempotencyKey) {
        if (!properties.enabled()) {
            throw ApiException.unavailable("GIFT_ME_UNAVAILABLE");
        }
        limits.count("gift-claim", recipientId.toString(), 20, 3_600_000);
        String normalizedCode = normalizeCode(code);

        CustomerProfile recipient = profiles.findById(recipientId).orElseThrow(ApiException::missing);
        String recipientPhone = recipient.phone();
        if (recipientPhone == null || recipientPhone.isBlank()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PHONE_VERIFICATION_REQUIRED");
        }

        GiftOrder gift = store.byCodeForUpdate(normalizedCode).orElseThrow(ApiException::missing);
        if (!gift.recipientPhone().equals(recipientPhone)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "GIFT_PHONE_MISMATCH");
        }

        if (gift.status() != GiftStatus.READY_TO_CLAIM) {
            if (recipientId.equals(gift.claimedBy()) && idempotencyKey.equals(gift.claimIdempotencyKey())) {
                Payment p = paymentStore.byId(gift.paymentId()).orElseThrow();
                return toView(gift, p, recipientId, recipientPhone);
            }
            if (gift.status() == GiftStatus.EXPIRED) {
                throw ApiException.conflict("GIFT_EXPIRED");
            }
            if (gift.status() == GiftStatus.CANCELLED) {
                throw ApiException.conflict("GIFT_CANCELLED");
            }
            if (gift.status() == GiftStatus.PAYMENT_PENDING) {
                throw ApiException.conflict("GIFT_NOT_FUNDED");
            }
            throw ApiException.conflict("GIFT_ALREADY_CLAIMED");
        }

        if (!gift.expiresAt().isAfter(clock.instant())) {
            throw ApiException.conflict("GIFT_EXPIRED");
        }

        Payment payment = paymentStore.byId(gift.paymentId()).orElseThrow(ApiException::missing);
        if (payment.status() != PaymentStatus.FUNDED) {
            throw ApiException.conflict("GIFT_NOT_FUNDED");
        }

        store.markClaimed(gift.id(), recipientId, idempotencyKey);
        store.recordEvent(gift.id(), recipientId, "GIFT_CLAIMED", "Claimed by verified mobile " + Inputs.maskIndianPhone(recipientPhone));
        audit.record(recipientId, gift.id(), "GIFT_CLAIMED");

        paymentProgress.wakeGiftFulfillment(payment.id());
        store.updateStatus(gift.id(), GiftStatus.FULFILLING, null);

        GiftOrder updated = store.byId(gift.id()).orElseThrow();
        registry.requireActive(updated.category()).onGiftClaimed(updated, customerPhone(updated.senderId()));

        return toView(updated, paymentStore.byId(payment.id()).orElse(payment), recipientId, recipientPhone);
    }

    @Transactional
    public GiftView cancel(UUID senderId, UUID giftId) {
        GiftOrder gift = store.byIdForUpdate(giftId).orElseThrow(ApiException::missing);
        if (!gift.senderId().equals(senderId)) {
            throw ApiException.missing();
        }
        if (gift.status() == GiftStatus.CANCELLED || "CANCELLED_BY_SENDER".equals(gift.lastError())) {
            return toView(gift, paymentStore.byId(gift.paymentId()).orElseThrow(), senderId, customerPhone(senderId));
        }
        if (gift.status() != GiftStatus.READY_TO_CLAIM || !gift.expiresAt().isAfter(clock.instant())) {
            throw ApiException.conflict("GIFT_CANNOT_BE_CANCELLED");
        }
        store.updateStatus(gift.id(), GiftStatus.CANCELLED, "CANCELLED_BY_SENDER");
        store.recordEvent(gift.id(), senderId, "GIFT_CANCELLED", "Cancelled by sender before claim");
        audit.record(senderId, gift.id(), "GIFT_CANCELLED");
        paymentProgress.initiateGiftRefund(gift.paymentId(), "GIFT_CANCELLED_BY_SENDER");

        GiftOrder updated = store.byId(gift.id()).orElseThrow();
        Payment payment = paymentStore.byId(updated.paymentId()).orElseThrow();
        return toView(updated, payment, senderId, customerPhone(senderId));
    }

    @Transactional
    public GiftView remind(UUID senderId, UUID giftId) {
        GiftOrder gift = store.byIdForUpdate(giftId).orElseThrow(ApiException::missing);
        if (!gift.senderId().equals(senderId)) {
            throw ApiException.missing();
        }
        if (gift.status() != GiftStatus.READY_TO_CLAIM || !gift.expiresAt().isAfter(clock.instant())) {
            throw ApiException.conflict("GIFT_REMINDER_UNAVAILABLE");
        }
        limits.count("gift-remind", gift.id().toString(), 1, 3_600_000);
        store.markReminderSent(gift.id());
        store.recordEvent(gift.id(), senderId, "GIFT_REMINDER_SENT", "Manual reminder sent by sender");
        registry.requireActive(gift.category()).onGiftReminder(gift);

        GiftOrder updated = store.byId(gift.id()).orElseThrow();
        Payment payment = paymentStore.byId(updated.paymentId()).orElseThrow();
        return toView(updated, payment, senderId, customerPhone(senderId));
    }

    @Transactional
    public void expireGift(UUID giftId) {
        GiftOrder lockedGift = store.byIdForSweep(giftId).orElse(null);
        if (lockedGift == null || lockedGift.status() != GiftStatus.READY_TO_CLAIM
                || lockedGift.expiresAt().isAfter(clock.instant())) {
            return;
        }
        store.updateStatus(lockedGift.id(), GiftStatus.EXPIRED, "CLAIM_WINDOW_EXPIRED");
        store.recordEvent(lockedGift.id(), null, "GIFT_EXPIRED", "Unclaimed gift expired after TTL");
        audit.record(null, lockedGift.id(), "GIFT_EXPIRED");
        paymentProgress.initiateGiftRefund(lockedGift.paymentId(), "GIFT_EXPIRED_UNCLAIMED");
        Payment payment = paymentStore.byId(lockedGift.paymentId()).orElseThrow();
        GiftOrder updated = store.byId(lockedGift.id()).orElse(lockedGift);
        registry.requireActive(updated.category()).onGiftFailedOrRefunded(
                updated, payment, customerPhone(updated.senderId()), "EXPIRED");
    }

    @Transactional
    public void sendScheduledReminder(UUID giftId) {
        GiftOrder lockedGift = store.byIdForSweep(giftId).orElse(null);
        if (lockedGift == null || lockedGift.status() != GiftStatus.READY_TO_CLAIM
                || lockedGift.reminderSentAt() != null || !lockedGift.expiresAt().isAfter(clock.instant().plus(Duration.ofHours(2)))) {
            return;
        }
        store.markReminderSent(lockedGift.id());
        store.recordEvent(lockedGift.id(), null, "GIFT_REMINDER_AUTO", "Scheduled reminder sent");
        registry.requireActive(lockedGift.category()).onGiftReminder(lockedGift);
    }

    @Override
    public ServiceKind fulfillmentServiceKind(Payment payment) {
        return store.byPaymentId(payment.id())
                .map(gift -> registry.requireActive(gift.category()).fulfillmentServiceKind())
                .orElse(ServiceKind.PREPAID);
    }

    @Override
    public boolean isClaimedForFulfillment(Payment payment) {
        return store.byPaymentId(payment.id())
                .map(g -> g.status() == GiftStatus.CLAIMED || g.status() == GiftStatus.FULFILLING)
                .orElse(false);
    }

    @Override
    @Transactional
    public void onPaymentFunded(Payment payment) {
        GiftOrder gift = store.byPaymentIdForUpdate(payment.id()).orElse(null);
        if (gift == null || gift.status() != GiftStatus.PAYMENT_PENDING) {
            return;
        }
        Instant claimExpiresAt = clock.instant().plus(Duration.ofHours(properties.claimTtlHours()));
        store.markReadyToClaim(gift.id(), claimExpiresAt);
        store.recordEvent(gift.id(), null, "GIFT_FUNDED", "Payment captured; ready for recipient claim");
        GiftOrder updated = store.byId(gift.id()).orElseThrow();
        registry.requireActive(updated.category()).onGiftFunded(updated, decryptMessage(updated));
    }

    @Override
    @Transactional
    public void onPaymentStatusChanged(Payment payment, PaymentStatus status) {
        GiftOrder gift = store.byPaymentIdForUpdate(payment.id()).orElse(null);
        if (gift == null) {
            return;
        }
        var handler = registry.requireActive(gift.category());
        String senderPhone = customerPhone(gift.senderId());
        switch (status) {
            case PROCESSING, PENDING_PROVIDER, UNKNOWN_PROVIDER -> {
                if (gift.status() == GiftStatus.CLAIMED) {
                    store.updateStatus(gift.id(), GiftStatus.FULFILLING, null);
                }
            }
            case SUCCESS -> {
                if (gift.status() != GiftStatus.FULFILLED) {
                    store.markFulfilled(gift.id());
                    store.recordEvent(gift.id(), null, "GIFT_FULFILLED", "Fulfillment completed");
                    GiftOrder updated = store.byId(gift.id()).orElseThrow();
                    handler.onGiftFulfilled(updated, payment, senderPhone);
                }
            }
            case EXPIRED, REJECTED -> {
                if (gift.status() == GiftStatus.PAYMENT_PENDING) {
                    store.updateStatus(gift.id(), GiftStatus.FAILED, status.name());
                    store.recordEvent(gift.id(), null, "GIFT_CHECKOUT_CLOSED", status.name());
                }
            }
            case FAILED, REVERSED -> {
                if (gift.status() != GiftStatus.EXPIRED && gift.status() != GiftStatus.CANCELLED
                        && gift.status() != GiftStatus.FAILED && gift.status() != GiftStatus.REFUND_PENDING
                        && gift.status() != GiftStatus.REFUNDED) {
                    store.updateStatus(gift.id(), GiftStatus.FAILED, payment.lastIssue());
                    store.recordEvent(gift.id(), null, "GIFT_FAILED", status.name());
                    GiftOrder updated = store.byId(gift.id()).orElseThrow();
                    handler.onGiftFailedOrRefunded(updated, payment, senderPhone, "FAILED_INIT");
                }
            }
            case REFUND_PENDING -> {
                if (gift.status() != GiftStatus.REFUND_PENDING && gift.status() != GiftStatus.REFUNDED) {
                    store.updateStatus(gift.id(), GiftStatus.REFUND_PENDING, null);
                    store.recordEvent(gift.id(), null, "GIFT_REFUND_PENDING", "Refund initiated");
                }
            }
            case REFUNDED -> {
                if (gift.status() != GiftStatus.REFUNDED) {
                    store.updateStatus(gift.id(), GiftStatus.REFUNDED, null);
                    store.recordEvent(gift.id(), null, "GIFT_REFUNDED", "Refund completed");
                    GiftOrder updated = store.byId(gift.id()).orElseThrow();
                    handler.onGiftFailedOrRefunded(updated, payment, senderPhone, "REFUNDED");
                }
            }
            default -> {}
        }
    }

    private Optional<GiftOrder> findByIdOrCode(String idOrCode) {
        String raw = idOrCode.strip();
        try {
            return store.byId(UUID.fromString(raw));
        } catch (IllegalArgumentException ignored) {
            return store.byCode(normalizeCode(raw));
        }
    }

    private boolean canView(GiftOrder gift, Payment payment, UUID viewerId, String viewerPhone) {
        if (gift.senderId().equals(viewerId) || viewerId.equals(gift.claimedBy())) {
            return true;
        }
        return viewerPhone != null && viewerPhone.equals(gift.recipientPhone())
                && gift.status() != GiftStatus.PAYMENT_PENDING && payment.captureId() != null;
    }

    private GiftView toView(GiftOrder gift, Payment payment, UUID viewerId, String viewerPhone) {
        boolean isSender = gift.senderId().equals(viewerId);
        boolean isRecipient = viewerId.equals(gift.claimedBy())
                || (viewerPhone != null && viewerPhone.equals(gift.recipientPhone()));
        boolean phoneMatches = viewerPhone != null && viewerPhone.equals(gift.recipientPhone());
        boolean canClaim = gift.status() == GiftStatus.READY_TO_CLAIM
                && gift.expiresAt().isAfter(clock.instant())
                && phoneMatches;
        boolean canCancel = isSender && gift.status() == GiftStatus.READY_TO_CLAIM
                && gift.expiresAt().isAfter(clock.instant());
        boolean canRemind = canCancel && (gift.reminderSentAt() == null
                || gift.reminderSentAt().plus(Duration.ofHours(1)).isBefore(clock.instant()));

        String checkoutOrderId = isSender && payment.status() == PaymentStatus.PENDING_PAYMENT
                && payment.checkoutExpiresAt().isAfter(clock.instant())
                ? payment.orderId()
                : null;
        Instant checkoutExpiresAt = isSender ? payment.checkoutExpiresAt() : null;

        return new GiftView(
                gift.id(),
                gift.giftCode(),
                gift.category(),
                gift.senderName(),
                gift.recipientName(),
                Inputs.maskIndianPhone(gift.recipientPhone()),
                (isSender || isRecipient) ? Inputs.localIndianPhone(gift.recipientPhone()) : null,
                gift.occasion(),
                decryptMessage(gift),
                gift.amountMinor(),
                "INR",
                gift.status(),
                payment.status().name(),
                gift.paymentId(),
                checkoutOrderId,
                checkoutExpiresAt,
                whatsapp.publicGiftUrl(gift.giftCode()),
                parseSummary(gift.summaryJson()),
                isSender,
                isRecipient,
                canClaim,
                canCancel,
                canRemind,
                gift.expiresAt(),
                gift.claimedAt(),
                gift.fulfilledAt(),
                gift.createdAt(),
                gift.updatedAt()
        );
    }

    private String decryptMessage(GiftOrder gift) {
        if (gift.encryptedMessage() == null) {
            return null;
        }
        return new String(encryption.decrypt("gift:" + gift.id() + ":msg", gift.encryptedMessage()),
                StandardCharsets.UTF_8);
    }

    private Map<String, Object> parseSummary(String json) {
        try {
            return mapper.readValue(json, MAP_TYPE);
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private String customerPhone(UUID ownerId) {
        return jdbc.queryForList("SELECT phone FROM customer_account WHERE id = ?", String.class, ownerId)
                .stream().findFirst().orElse(null);
    }

    private static String generateGiftCode() {
        var sb = new StringBuilder(16);
        sb.append("GFT-");
        for (int i = 0; i < 12; i++) {
            sb.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
        }
        return sb.toString();
    }

    private static String normalizeCode(String code) {
        String clean = code == null ? "" : code.strip().toUpperCase(Locale.ROOT);
        if (!clean.matches("GFT-[A-Z0-9]{6,14}")) {
            throw ApiException.missing();
        }
        return clean;
    }

    public record CreateRequest(
            String category,
            String recipientPhone,
            String recipientName,
            String occasion,
            String message,
            JsonNode payload
    ) {}

    public record GiftPage(List<GiftView> gifts, String nextCursor) {}

    public record ReceivedPage(List<GiftView> gifts, List<GiftView> pendingClaim, String nextCursor) {}

    record Cursor(Instant createdAt, UUID id) {
        static Cursor decode(String value) {
            if (value == null || value.isBlank()) {
                return new Cursor(null, null);
            }
            try {
                String decoded = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
                String[] parts = decoded.split("\\|", -1);
                if (parts.length == 2) {
                    return new Cursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
                }
            } catch (Exception ignored) {
                // Handled below
            }
            throw ApiException.invalid("INVALID_CURSOR");
        }

        static String encode(GiftOrder gift) {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((gift.createdAt() + "|" + gift.id()).getBytes(StandardCharsets.UTF_8));
        }
    }
}
