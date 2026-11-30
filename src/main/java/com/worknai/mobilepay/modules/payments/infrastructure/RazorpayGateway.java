package com.worknai.mobilepay.modules.payments.infrastructure;

import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import com.worknai.mobilepay.modules.disputes.application.DisputeGateway;
import com.worknai.mobilepay.modules.payments.domain.PaymentGateway;
import com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class RazorpayGateway implements PaymentGateway, DisputeGateway {
    private final MobilePayProperties.Razorpay config;
    private final ObjectMapper mapper;
    private final ProviderHttp.Channel read;
    private final ProviderHttp.Channel write;
    private final ProviderHttp.Channel disputeRead;

    RazorpayGateway(MobilePayProperties properties, ObjectMapper mapper, ProviderHttp.Transport transport) {
        this.config = properties.razorpay();
        this.mapper = mapper;
        this.read = transport.channel("razorpay_read");
        this.write = transport.channel("razorpay_write");
        this.disputeRead = transport.channel("razorpay_dispute_read");
    }

    public JsonNode createOrder(UUID payment, long amountMinor) {
        return call(HttpMethod.POST, "/v1/orders", Map.of("receipt", payment.toString(), "amount", amountMinor,
                "currency", "INR", "partial_payment", false), null);
    }

    public JsonNode ordersByReceipt(UUID payment) {
        return get("/v1/orders?count=2&receipt=" + payment);
    }

    public JsonNode paymentsForOrder(String orderId) {
        return get("/v1/orders/" + segment(orderId) + "/payments");
    }

    public JsonNode payment(String paymentId) {
        return get("/v1/payments/" + segment(paymentId));
    }

    public JsonNode createRefund(String captureId, UUID payment, long amountMinor) {
        return call(HttpMethod.POST, "/v1/payments/" + segment(captureId) + "/refund", Map.of(
                "amount", amountMinor, "speed", "normal", "receipt", payment.toString()), payment.toString());
    }

    public JsonNode refund(String captureId, String refundId) {
        return get("/v1/payments/" + segment(captureId) + "/refunds/" + segment(refundId));
    }

    @Override
    public JsonNode disputes(int limit, int skip) {
        return call(disputeRead, HttpMethod.GET, "/v1/disputes?count=" + limit + "&skip=" + skip, null, null);
    }

    @Override
    public JsonNode dispute(String disputeId) {
        return call(disputeRead, HttpMethod.GET, "/v1/disputes/" + segment(disputeId), null, null);
    }

    private JsonNode get(String path) {
        return call(HttpMethod.GET, path, null, null);
    }

    private String segment(String id) {
        return PayonclickClient.segment(id);
    }

    private JsonNode call(HttpMethod method, String path, Object body, String refundKey) {
        return call(method == HttpMethod.GET ? read : write, method, path, body, refundKey);
    }

    private JsonNode call(ProviderHttp.Channel channel, HttpMethod method, String path, Object body, String refundKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(config.keyId(), config.keySecret());
        if (refundKey != null) {
            headers.set("X-Refund-Idempotency", refundKey);
        }
        byte[] bytes = body == null ? new byte[0] : mapper.writeValueAsBytes(body);
        return channel.call(method, config.url().resolve(path), headers, bytes, reply -> {
            if (reply.status() < 200 || reply.status() >= 300) {
                throw new ProviderFailure(reply.status(), "GATEWAY_REQUEST_FAILED", false);
            }
            if (!reply.json().isObject()) {
                throw ProviderHttp.invalidResponse();
            }
            return reply.json();
        });
    }
}
