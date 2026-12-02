package com.worknai.mobilepay.modules.providers.payonclick;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import com.worknai.mobilepay.modules.providers.application.FulfillmentProvider;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class PayonclickClient implements FulfillmentProvider {
    public static final String BBPS = "/ext/v1/bbps";
    public static final String RECHARGE = "/ext/v1/recharge";
    private static final Set<String> CLIENT_CODES = Set.of(
            "OPERATOR_NOT_DETECTED", "CIRCLE_NOT_DETECTED", "BILLER_NOT_AVAILABLE", "INVALID_PARAM",
            "AGT_UNSUPPORTED", "BILL_FETCH_FAILED", "INVALID_NUMBER", "INVALID_AMOUNT", "OPERATOR_NOT_FOUND",
            "OPERATOR_UNAVAILABLE", "INSUFFICIENT_BALANCE", "INVALID_TPIN", "INVALID_BILL_TOKEN",
            "BILL_TOKEN_EXPIRED", "BILLER_PARAMS_CHANGED", "NO_BILL_DUE", "TRANSACTION_NOT_FOUND",
            "PAYMENT_IN_PROGRESS", "BILLER_BUSY", "RATE_LIMITED", "SERVICE_DISABLED");
    private static final Set<String> NO_DEBIT = Set.of(
            "INVALID_NUMBER", "INVALID_AMOUNT", "INSUFFICIENT_BALANCE", "INVALID_TPIN", "OPERATOR_UNAVAILABLE",
            "BILL_TOKEN_EXPIRED", "OPERATOR_NOT_FOUND");

    private final MobilePayProperties.Payonclick config;
    private final Clock clock;
    private final ObjectMapper mapper;
    private final RateLimits limits;
    private final ProviderHttp.Channel customerReads;
    private final ProviderHttp.Channel statusReads;
    private final ProviderHttp.Channel writes;

    public PayonclickClient(MobilePayProperties properties, Clock clock, ObjectMapper mapper, RateLimits limits,
                           ProviderHttp.Transport transport) {
        this.config = properties.payonclick();
        this.clock = clock;
        this.mapper = mapper;
        this.limits = limits;
        this.customerReads = transport.channel("payonclick_catalog");
        this.statusReads = transport.channel("payonclick_status");
        this.writes = transport.channel("payonclick_submit");
    }

    public static String sign(String secret, String method, String path, String query, String timestamp,
                              String nonce, byte[] body) {
        String canonical = String.join("\n", "POC1", method, path, query, timestamp, nonce, Crypto.sha256(body));
        return Crypto.hmac(secret, Crypto.utf8(canonical));
    }

    private static boolean confirmedNoDebit(ProviderFailure failure) {
        return !failure.transientFailure() && NO_DEBIT.contains(failure.getMessage());
    }

    public JsonNode catalog(String path, Map<String, ?> query) {
        return request(customerReads, HttpMethod.GET, path, query, null, true);
    }

    public JsonNode fetchBill(Object body) {
        return request(customerReads, HttpMethod.POST, BBPS + "/bill/fetch", Map.of(), body, true);
    }

    public JsonNode raiseComplaint(Object body) {
        return request(writes, HttpMethod.POST, BBPS + "/complaint", Map.of(), body, false);
    }

    @Override
    public boolean canRecharge(ServiceKind kind, long amountMinor, int operator) {
        JsonNode quote = request(statusReads, HttpMethod.GET, RECHARGE + "/quote",
                Map.of("operator_id", operator, "amount", amountMinor / 100), null, false);
        if (!quote.path("operator_id").isIntegralNumber() || !quote.path("sufficient").isBoolean()
                || !kind.name().equals(quote.path("service").asString()) || quote.path("operator_id").asInt() != operator
                || !quote.path("amount").isNumber() || Inputs.rupees(amountMinor).compareTo(quote.path("amount").decimalValue()) != 0) {
            throw ProviderHttp.invalidResponse();
        }
        return quote.path("sufficient").asBoolean();
    }

    @Override
    public JsonNode submit(ServiceKind kind, long amountMinor, String clientReference, JsonNode target) {
        try {
            if (kind.isBill()) {
                return request(writes, HttpMethod.POST, BBPS + "/bill/pay", Map.of(), Map.of(
                        "bill_token", target.path("token").asString(), "amount", Inputs.rupees(amountMinor),
                        "tpin", config.tpin(), "client_reference", clientReference), false);
            }
            return request(writes, HttpMethod.POST, RECHARGE + "/recharge", Map.of(), Map.of(
                    "operator_id", target.path("operator").asInt(), "number", target.path("number").asString(),
                    "amount", amountMinor / 100, "tpin", config.tpin(), "client_reference", clientReference), false);
        } catch (ProviderFailure failure) {
            if (confirmedNoDebit(failure)) throw new FulfillmentProvider.NotDebited(failure.getMessage());
            throw failure;
        }
    }

    @Override
    public JsonNode byClientReference(ServiceKind kind, String clientReference) {
        return status(kind, "/transaction/by-client-reference/" + segment(clientReference));
    }

    @Override
    public JsonNode byReference(ServiceKind kind, String reference) {
        return status(kind, "/transaction/" + segment(reference));
    }

    public static String segment(String value) {
        if (!value.matches(Inputs.IDENTIFIER)) {
            throw ProviderHttp.invalidResponse();
        }
        return value;
    }

    private JsonNode status(ServiceKind kind, String path) {
        return request(statusReads, HttpMethod.GET, (kind.isBill() ? BBPS : RECHARGE) + path, Map.of(), null, false);
    }

    private JsonNode request(ProviderHttp.Channel channel, HttpMethod method, String path, Map<String, ?> parameters,
                             Object payload, boolean catalogue) {
        if (!config.configured()) {
            throw new ProviderFailure(503, "PROVIDER_UNAVAILABLE", true);
        }
        try {
            if (catalogue) {
                limits.providerQuota("poc-catalogue", config.keyId(), Math.max(1, config.requestsPerMinute() * 2 / 3));
            }
            limits.providerQuota("poc-global", config.keyId(), config.requestsPerMinute());
        } catch (ApiException exception) {
            throw new ProviderFailure(exception.status().value(), exception.getMessage(), true);
        }
        String query = parameters.entrySet().stream().filter(entry -> entry.getValue() != null)
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue().toString()))
                .collect(Collectors.joining("&"));
        URI uri = config.url().resolve(path + (query.isEmpty() ? "" : "?" + query));
        byte[] body = payload == null ? new byte[0] : mapper.writeValueAsBytes(payload);
        String timestamp = Long.toString(clock.instant().getEpochSecond());
        String nonce = Crypto.nonce();
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Api-Key-Id", config.keyId());
        headers.set("X-Timestamp", timestamp);
        headers.set("X-Nonce", nonce);
        headers.set("X-Signature", sign(config.signingSecret(), method.name(), uri.getRawPath(),
                uri.getRawQuery() == null ? "" : uri.getRawQuery(), timestamp, nonce, body));
        return channel.call(method, uri, headers, body, this::envelope);
    }

    private JsonNode envelope(ProviderHttp.Reply reply) {
        JsonNode response = reply.json();
        if (reply.status() >= 200 && reply.status() < 300 && response.path("success").isBoolean()
                && response.path("success").asBoolean(false)
                && !response.path("data").isMissingNode() && !response.path("data").isNull()) {
            return response.path("data");
        }
        String code = response.path("error").path("code").asString("");
        if (reply.status() >= 400 || response.path("success").isBoolean() && !response.path("success").asBoolean()) {
            int status = reply.status() >= 400 ? reply.status() : 502;
            throw new ProviderFailure(status, CLIENT_CODES.contains(code) ? code : "PROVIDER_REJECTED", false);
        }
        throw ProviderHttp.invalidResponse();
    }

    private String encode(String value) {
        return UriUtils.encode(value, StandardCharsets.UTF_8);
    }
}
