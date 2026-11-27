package com.worknai.mobilepay.modules.billpayments.application;

import static com.worknai.mobilepay.modules.providers.application.ServiceKind.BBPS;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.modules.payments.application.PaymentOrders;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient;
import com.worknai.mobilepay.modules.risk.application.OrderLimits;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class BillPayments {
    private final PayonclickClient provider;
    private final PaymentOrders orders;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final PayloadEncryption encryption;
    private final RateLimits limits;
    private final OrderLimits orderLimits;
    private final Clock clock;

    public BillPayments(PayonclickClient provider, PaymentOrders orders, JdbcTemplate jdbc, ObjectMapper mapper,
                        PayloadEncryption encryption, RateLimits limits, OrderLimits orderLimits, Clock clock) {
        this.provider = provider;
        this.orders = orders;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.encryption = encryption;
        this.limits = limits;
        this.orderLimits = orderLimits;
        this.clock = clock;
    }

    public FetchedBill fetch(UUID owner, String biller, String mobile, List<CustomerParam> params) {
        limits.count("bill-fetch", owner.toString(), 15, 60_000);
        if (params.stream().map(CustomerParam::paramName).distinct().count() != params.size()) {
            throw ApiException.invalid("DUPLICATE_CUSTOMER_PARAMETER");
        }
        JsonNode data;
        Instant fetchedAt = clock.instant();
        try {
            data = provider.fetchBill(Map.of("biller_id", biller, "mobile_number", mobile, "customer_params", params));
        } catch (ProviderFailure failure) {
            throw failure.onRead();
        }

        String token = data.path("bill_token").asString("");
        boolean manual = data.path("allow_manual_amount").asBoolean(false);
        int ttl = data.path("expires_in").asInt(0);
        JsonNode bill = data.path("bill");
        Long amount = amount(bill.path("bill_amount"));
        Long minimum = amount(bill.path("minimum_due"));
        String fetchStatus = data.path("fetch_status").asString("");
        if (token.isBlank() || token.length() > 4096 || !biller.equals(data.path("biller_id").asString()) || ttl <= 0
                || !("SUCCESS".equals(fetchStatus) && amount != null || "FAILED".equals(fetchStatus) && manual)) {
            throw ApiException.unavailable("INVALID_PROVIDER_RESPONSE");
        }

        UUID context = UUID.randomUUID();
        Instant expires = fetchedAt.plusSeconds(Math.min(ttl, 900));
        var secret = mapper.createObjectNode().put("biller", biller).put("token", token);
        jdbc.update("""
                INSERT INTO bill_context (id, owner_id, biller_id, encrypted_context, amount_minor,
                    minimum_minor, manual_amount, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, context, owner, biller, encryption.encrypt("bill:" + context, mapper.writeValueAsBytes(secret)),
                amount, minimum, manual, Timestamp.from(expires));
        return new FetchedBill(context, biller, data.path("biller_name").asString(""), fetchStatus,
                amount, minimum, manual, expires, bill.isObject() ? bill : null);
    }

    @Transactional
    public Payment create(UUID owner, String key, UUID contextId, long amountMinor) {
        orders.requireEnabled();
        orderLimits.lockCustomer(owner);
        String hash = orders.requestHash(BBPS, amountMinor, contextId);
        var existing = orders.replay(owner, key, hash);
        if (existing.isPresent()) {
            return existing.get();
        }
        var context = jdbc.query("""
                SELECT encrypted_context, amount_minor, minimum_minor, manual_amount, expires_at
                FROM bill_context WHERE id = ? AND owner_id = ?
                """, (row, index) -> new Context(row.getBytes(1), row.getObject(2, Long.class), row.getObject(3, Long.class),
                row.getBoolean(4), row.getTimestamp(5).toInstant()), contextId, owner)
                .stream().findFirst().orElseThrow(ApiException::missing);
        if (context.minimum() != null && amountMinor < context.minimum()
                || !context.manual() && (context.amount() == null || amountMinor != context.amount())) {
            throw ApiException.invalid("INVALID_BILL_AMOUNT");
        }
        if (!context.expiry().isAfter(clock.instant()) || context.encrypted() == null) {
            throw ApiException.conflict("BILL_CONTEXT_EXPIRED");
        }
        JsonNode target = mapper.readTree(encryption.decrypt("bill:" + contextId, context.encrypted()));
        return orders.create(owner, BBPS, key, hash, amountMinor, target, contextId, context.expiry());
    }

    private Long amount(JsonNode node) {
        if (node.isMissingNode() || node.isNull() || node.asString("").isBlank()) {
            return null;
        }
        try {
            long minor = new BigDecimal(node.asString()).movePointRight(2).longValueExact();
            if (minor >= 0) {
                return minor;
            }
        } catch (NumberFormatException | ArithmeticException ignored) {
            // Reject values at unsupported precision.
        }
        throw ApiException.unavailable("INVALID_PROVIDER_RESPONSE");
    }

    public record CustomerParam(String paramName, String paramValue) {}

    public record FetchedBill(UUID contextId, String billerId, String billerName, String fetchStatus, Long amountMinor,
                              Long minimumMinor, boolean manualAmount, Instant expiresAt, JsonNode bill) {}

    private record Context(byte[] encrypted, Long amount, Long minimum, boolean manual, Instant expiry) {}
}
