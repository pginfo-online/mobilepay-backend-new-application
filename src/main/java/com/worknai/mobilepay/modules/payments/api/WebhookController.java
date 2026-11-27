package com.worknai.mobilepay.modules.payments.api;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.modules.payments.application.PaymentSignals;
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

    WebhookController(MobilePayProperties properties, PaymentSignals signals, ObjectMapper mapper) {
        this.properties = properties;
        this.signals = signals;
        this.mapper = mapper;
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

    @PostMapping(path = "/razorpay", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void razorpay(@RequestHeader(value = "X-Razorpay-Signature", required = false) String signature,
                  @RequestHeader("X-Razorpay-Event-Id") String delivery, @RequestBody byte[] body) {
        verify(properties.razorpay().webhookSecret(), "", signature, body);
        JsonNode payload = decode(body);
        String event = payload.path("event").asString("");
        if (delivery.length() > 128) {
            throw ApiException.invalid("INVALID_WEBHOOK_ENVELOPE");
        }
        if (!"payment.captured".equals(event) && !"order.paid".equals(event)) {
            return;
        }
        String order = payload.path("payload").path("payment").path("entity").path("order_id").asString("");
        if (!order.matches("order_[A-Za-z0-9]{1,70}") && "order.paid".equals(event)) {
            order = payload.path("payload").path("order").path("entity").path("id").asString("");
        }
        if (order.matches("order_[A-Za-z0-9]{1,70}")) {
            signals.captureWebhook(Crypto.sha256(body), order);
        }
    }

    private JsonNode decode(byte[] body) {
        try {
            return mapper.readTree(body);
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
