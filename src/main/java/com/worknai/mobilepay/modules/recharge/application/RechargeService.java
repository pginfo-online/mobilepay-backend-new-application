package com.worknai.mobilepay.modules.recharge.application;

import static com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient.RECHARGE;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.payments.application.PaymentOrders;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.providers.application.ProviderCatalogue;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class RechargeService {
    private final ProviderCatalogue catalogue;
    private final PaymentOrders orders;
    private final ObjectMapper mapper;

    public RechargeService(ProviderCatalogue catalogue, PaymentOrders orders, ObjectMapper mapper) {
        this.catalogue = catalogue;
        this.orders = orders;
        this.mapper = mapper;
    }

    public JsonNode operators(ServiceKind service) {
        return catalogue.cached(RECHARGE + "/operators", Map.of("service", service.name()), Duration.ofMinutes(10));
    }

    public JsonNode lookup(ServiceKind service, String number) {
        return catalogue.live(RECHARGE + "/operator-fetch",
                Map.of("service", service.name(), "number", Inputs.accountNumber(number, service == ServiceKind.PREPAID)));
    }

    public JsonNode plans(ServiceKind service, int operator, String circleCode, String number) {
        Map<String, Object> query = new HashMap<>();
        query.put("operator_id", operator);
        if (service == ServiceKind.PREPAID) {
            if (circleCode != null) {
                query.put("circle_code", circleCode);
            } else if (number != null) {
                query.put("number", Inputs.accountNumber(number, true));
                return catalogue.live(RECHARGE + "/plans", query);
            } else {
                throw ApiException.invalid("CIRCLE_OR_NUMBER_REQUIRED");
            }
        }
        return catalogue.cached(RECHARGE + "/plans", query, Duration.ofMinutes(3));
    }

    public Quote quote(ServiceKind service, int operator, long amountMinor) {
        validateAmount(amountMinor);
        JsonNode quote = catalogue.live(RECHARGE + "/quote", Map.of("operator_id", operator, "amount", amountMinor / 100));
        if (!service.name().equals(quote.path("service").asString()) || quote.path("operator_id").asInt(-1) != operator) {
            throw ApiException.invalid("INVALID_OPERATOR_FOR_SERVICE");
        }
        if (!quote.path("sufficient").isBoolean()) {
            throw ApiException.unavailable("INVALID_PROVIDER_RESPONSE");
        }
        return new Quote(operator, service, amountMinor, "INR", quote.path("sufficient").asBoolean());
    }

    public Payment create(UUID owner, ServiceKind kind, String key, int operatorId, String rawNumber, long amountMinor) {
        orders.requireEnabled();
        String number = Inputs.accountNumber(rawNumber, kind == ServiceKind.PREPAID);
        String hash = orders.requestHash(kind, amountMinor, new Object[]{operatorId, number});
        var existing = orders.replay(owner, key, hash);
        if (existing.isPresent()) {
            return existing.get();
        }
        validateAmount(amountMinor);
        JsonNode target = mapper.createObjectNode().put("number", number).put("operator", operatorId);
        return orders.create(owner, kind, key, hash, amountMinor, target, null, null);
    }

    private void validateAmount(long amountMinor) {
        if (amountMinor < 100 || amountMinor > 5_000_000 || amountMinor % 100 != 0) {
            throw ApiException.invalid("RECHARGE_REQUIRES_WHOLE_RUPEES");
        }
    }

    public record Quote(int operatorId, ServiceKind service, long amountMinor, String currency, boolean available) {}
}
