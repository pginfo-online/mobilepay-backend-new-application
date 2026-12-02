package com.worknai.mobilepay.modules.payments.api;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.modules.payments.application.PaymentSignals;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/webhooks")
class WebhookController {
    private static final Set<String> PROVIDER_EVENTS = Set.of("bill.pending", "bill.success", "bill.failed", "bill.refunded",
            "recharge.pending", "recharge.success", "recharge.failed");
    private final MobilePayProperties properties;
    private final PaymentSignals signals;
    private final ObjectMapper mapper;
    private final Clock clock;

    WebhookController(MobilePayProperties properties, PaymentSignals signals, ObjectMapper mapper, Clock clock) {
        this.properties = properties;
        this.signals = signals;
        this.mapper = mapper;
        this.clock = clock;
    }

    @PostMapping(path = "/payonclick", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void provider(@RequestHeader(value = "X-POC-Signature", required = false) String signature,
                  @RequestHeader("X-POC-Delivery-Id") String delivery,
                  @RequestHeader("X-POC-Event") String event,
                  @RequestBody byte[] body) {
        verify(properties.payonclick().webhookSecret(), "sha256=", signature, body);
        JsonNode payload = decode(body);
        if (!delivery.matches("[A-Za-z0-9_-]{1,128}") || !delivery.equals(payload.path("delivery_id").asString())
                || !event.equals(payload.path("event").asString())) {
            throw ApiException.invalid("INVALID_WEBHOOK_ENVELOPE");
        }
        if (!PROVIDER_EVENTS.contains(event)) {
            return;
        }
        JsonNode data = payload.path("data");
        String reference = data.path("reference_id").asString("");
        String client = data.path("client_reference").asString("");
        UUID id;
        try {
            id = UUID.fromString(client);
        } catch (IllegalArgumentException ignored) {
            return; // The Payonclick account can also carry transactions from other integrations.
        }
        if (client.equals(id.toString()) && reference.matches(Inputs.IDENTIFIER)) {
            signals.providerWebhook(delivery, id, event.startsWith("bill."), reference);
        }
    }

    @PostMapping(path = "/cashfree", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.OK)
    void cashfree(@RequestHeader("x-webhook-signature") String signature,
                  @RequestHeader("x-webhook-timestamp") String timestamp, @RequestBody byte[] body) {
        String secret = properties.cashfree().keySecret();
        if (!properties.moneyEnabled() || secret.isBlank() || !timestamp.matches("[0-9]{13}")
                || Long.parseLong(timestamp) > clock.millis() + Duration.ofMinutes(5).toMillis()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE");
        }
        byte[] prefix = Crypto.utf8(timestamp);
        byte[] signed = java.util.Arrays.copyOf(prefix, prefix.length + body.length);
        System.arraycopy(body, 0, signed, prefix.length, body.length);
        String expected = java.util.Base64.getEncoder().encodeToString(Crypto.hmacBytes(secret, signed));
        if (!Crypto.equalsSecret(expected, signature)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE");
        }
        JsonNode payload = decode(body);
        String type = payload.path("type").asString("");
        if (Set.of("DISPUTE_CREATED", "DISPUTE_UPDATED", "DISPUTE_CLOSED").contains(type)) {
            signals.dispute(payload.path("data"));
        } else if ("PAYMENT_SUCCESS_WEBHOOK".equals(type)) {
            JsonNode data = payload.path("data");
            String orderId = data.path("order").path("order_id").asString("");
            String paymentId = data.path("payment").path("cf_payment_id").asString("");
            if (orderId.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
                String delivery = paymentId.matches("[0-9]{1,32}") ? orderId + ":" + paymentId : Crypto.sha256(body);
                signals.captureWebhook(delivery, orderId);
            }
        }
    }

    private JsonNode decode(byte[] body) {
        try {
            JsonNode value = mapper.readTree(body);
            if (value == null || !value.isObject()) throw ApiException.invalid("INVALID_WEBHOOK_ENVELOPE");
            return value;
        } catch (tools.jackson.core.JacksonException ignored) {
            throw ApiException.invalid("INVALID_WEBHOOK_ENVELOPE");
        }
    }

    private void verify(String secret, String prefix, String signature, byte[] body) {
        if (!properties.moneyEnabled() || secret.isBlank()
                || !Crypto.equalsSecret(prefix + Crypto.hmac(secret, body), signature)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE");
        }
    }
}
