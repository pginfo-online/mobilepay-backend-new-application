package com.worknai.mobilepay.modules.payments.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import com.worknai.mobilepay.modules.risk.application.OrderLimits;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class PaymentOrders {
    private final MobilePayProperties config;
    private final PaymentStore store;
    private final JdbcTemplate jdbc;
    private final PayloadEncryption encryption;
    private final ObjectMapper mapper;
    private final AuditLog audit;
    private final Clock clock;
    private final OrderLimits limits;

    public PaymentOrders(MobilePayProperties config, PaymentStore store, JdbcTemplate jdbc,
                         PayloadEncryption encryption, ObjectMapper mapper, AuditLog audit, Clock clock, OrderLimits limits) {
        this.config = config;
        this.store = store;
        this.jdbc = jdbc;
        this.encryption = encryption;
        this.mapper = mapper;
        this.audit = audit;
        this.clock = clock;
        this.limits = limits;
    }

    public void requireEnabled() {
        if (!config.moneyEnabled()) {
            throw ApiException.unavailable("CHECKOUT_UNAVAILABLE");
        }
    }

    public String requestHash(ServiceKind kind, long amount, Object target) {
        return Crypto.sha256(mapper.writeValueAsBytes(new Object[]{kind.name(), amount, target}));
    }

    public Optional<Payment> replay(UUID owner, String key, String hash) {
        return store.byKey(owner, key).map(existing -> {
            if (!Crypto.equalsSecret(existing.requestHash(), hash)) {
                throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED");
            }
            return existing;
        });
    }

    @Transactional
    public Payment create(UUID owner, ServiceKind kind, String key, String hash, long amount, JsonNode target,
                          UUID billContext, Instant expires) {
        requireEnabled();
        limits.lockCustomer(owner);
        Optional<Payment> replay = replay(owner, key, hash);
        if (replay.isPresent()) {
            return replay.get();
        }

        if (!config.newOrdersEnabled()) {
            throw ApiException.unavailable("NEW_ORDERS_PAUSED");
        }
        limits.check(owner, amount);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT phone IS NOT NULL FROM customer_account WHERE id = ?", Boolean.class, owner))) {
            throw ApiException.conflict("CUSTOMER_PHONE_REQUIRED");
        }
        UUID id = UUID.randomUUID();
        Instant deadline = expires == null ? clock.instant().plus(Duration.ofMinutes(30)) : expires;
        if (!deadline.isAfter(clock.instant().plusSeconds(30))) {
            throw ApiException.conflict("BILL_CONTEXT_EXPIRED");
        }
        byte[] sealed = encryption.encrypt("payment:" + id, mapper.writeValueAsBytes(target));
        if (!store.insert(id, owner, kind, key, hash, billContext, amount, sealed, deadline)) {
            return replay(owner, key, hash).orElseThrow(() -> ApiException.conflict("BILL_CONTEXT_ALREADY_USED"));
        }
        jdbc.update("INSERT INTO payment_work (payment_id, stage, run_at) VALUES (?, 'CREATE_ORDER', now())", id);
        jdbc.update("INSERT INTO outbox_event (payment_id, event_type) VALUES (?, 'PAYMENT_CREATED')", id);
        audit.record(owner, id, "PAYMENT_CREATED");
        return store.byId(id).orElseThrow();
    }
}
