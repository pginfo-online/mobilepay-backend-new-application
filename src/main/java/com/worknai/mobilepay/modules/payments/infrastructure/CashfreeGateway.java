package com.worknai.mobilepay.modules.payments.infrastructure;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentGateway;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class CashfreeGateway implements PaymentGateway {
    private final MobilePayProperties.Cashfree config;
    private final ObjectMapper mapper;
    private final ProviderHttp.Channel read;
    private final ProviderHttp.Channel write;
    private final JdbcTemplate jdbc;

    CashfreeGateway(MobilePayProperties properties, ObjectMapper mapper, ProviderHttp.Transport transport, JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.config = properties.cashfree();
        this.mapper = mapper;
        this.read = transport.channel("cashfree_read");
        this.write = transport.channel("cashfree_write");
    }

    public JsonNode createOrder(Payment payment) {
        String phone = jdbc.queryForObject("SELECT phone FROM customer_account WHERE id = ?", String.class, payment.owner());
        if (phone == null || !phone.matches("(?:[+]91)?[0-9]{10}")) {
            throw new ProviderFailure(422, "CUSTOMER_PHONE_REQUIRED", true);
        }
        var payload = new HashMap<String, Object>(Map.of(
                "order_id", payment.id().toString(), "order_amount", BigDecimal.valueOf(payment.amountMinor(), 2),
                "order_currency", "INR", "order_expiry_time", payment.checkoutExpiresAt().toString(),
                "customer_details", Map.of("customer_id", payment.owner().toString(), "customer_phone", phone.substring(phone.length() - 10))));
        if (config.webhookUrl() != null) {
            payload.put("order_meta", Map.of("notify_url", config.webhookUrl().toString()));
        }
        return call(HttpMethod.POST, "/pg/orders", payload, payment.id().toString());
    }

    public JsonNode order(UUID payment) {
        return get("/pg/orders/" + payment);
    }

    public JsonNode paymentsForOrder(String orderId) {
        return get("/pg/orders/" + segment(orderId) + "/payments");
    }

    public JsonNode payment(String orderId, String paymentId) {
        return get("/pg/orders/" + segment(orderId) + "/payments/" + segment(paymentId));
    }

    public JsonNode refundsForOrder(String orderId) {
        return get("/pg/orders/" + segment(orderId) + "/refunds");
    }

    public JsonNode createRefund(String orderId, UUID payment, long amountMinor) {
        return call(HttpMethod.POST, "/pg/orders/" + segment(orderId) + "/refunds", Map.of(
                "refund_amount", BigDecimal.valueOf(amountMinor, 2), "refund_id", payment.toString()),
                UUID.nameUUIDFromBytes(("refund:" + payment).getBytes(StandardCharsets.UTF_8)).toString());
    }

    public JsonNode refund(String orderId, String refundId) {
        return get("/pg/orders/" + segment(orderId) + "/refunds/" + segment(refundId));
    }

    private JsonNode get(String path) {
        return call(HttpMethod.GET, path, null, null);
    }

    private String segment(String id) {
        if (!id.matches(Inputs.IDENTIFIER)) throw ProviderHttp.invalidResponse();
        return id;
    }

    private JsonNode call(HttpMethod method, String path, Object body, String idempotencyKey) {
        var channel = method == HttpMethod.GET ? read : write;
        HttpHeaders headers = new HttpHeaders();
        headers.set("x-client-id", config.keyId());
        headers.set("x-client-secret", config.keySecret());
        headers.set("x-api-version", "2025-01-01");
        if (idempotencyKey != null) {
            headers.set("x-idempotency-key", idempotencyKey);
        }
        byte[] bytes = body == null ? new byte[0] : mapper.writeValueAsBytes(body);
        return channel.call(method, config.url().resolve(path), headers, bytes, reply -> {
            if (reply.status() < 200 || reply.status() >= 300) {
                throw new ProviderFailure(reply.status(), "GATEWAY_REQUEST_FAILED", false);
            }
            if (!reply.json().isObject() && !reply.json().isArray()) {
                throw ProviderHttp.invalidResponse();
            }
            return reply.json();
        });
    }
}
