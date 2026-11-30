package com.worknai.mobilepay.modules.payments.application;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import java.math.BigDecimal;
import tools.jackson.databind.JsonNode;

final class PaymentVerification {
    private PaymentVerification() {}

    static String order(JsonNode value, Payment payment) {
        String id = value.path("id").asString("");
        if (!id.matches("order_[A-Za-z0-9]{1,70}") || !"order".equals(value.path("entity").asString())
                || !payment.id().toString().equals(value.path("receipt").asString())
                || !matchesInr(value, payment.amountMinor())) {
            throw ProviderHttp.invalidResponse();
        }
        return id;
    }

    static boolean captured(JsonNode value, Payment payment) {
        String id = value.path("id").asString("");
        if (!id.matches("pay_[A-Za-z0-9]{1,70}") || !"payment".equals(value.path("entity").asString())
                || !payment.orderId().equals(value.path("order_id").asString())
                || !matchesInr(value, payment.amountMinor()) || !"captured".equals(value.path("status").asString())
                || !value.path("captured").asBoolean(false)) {
            return false;
        }
        JsonNode refunded = value.path("amount_refunded");
        return refunded.isIntegralNumber() && refunded.canConvertToLong() && refunded.longValue() == 0;
    }

    private static boolean matchesInr(JsonNode value, long amount) {
        JsonNode actual = value.path("amount");
        return "INR".equals(value.path("currency").asString()) && actual.isIntegralNumber()
                && actual.canConvertToLong() && actual.longValue() == amount;
    }

    static String providerReference(JsonNode response, Payment payment) {
        String reference = response.path("reference_id").asString("");
        if (!reference.matches(Inputs.IDENTIFIER) || !payment.clientReference().equals(response.path("client_reference").asString())
                || payment.providerReference() != null && !payment.providerReference().equals(reference)) {
            throw ProviderHttp.invalidResponse();
        }
        return reference;
    }

    static boolean recipientAndAmount(JsonNode response, Payment payment, JsonNode target, ServiceKind expectedKind) {
        if (minor(response.path("amount")) != payment.amountMinor()) {
            throw ProviderHttp.invalidResponse();
        }
        if (expectedKind.isBill()) {
            if (!response.path("biller_id").isString()) {
                return false;
            }
            if (target != null && !target.path("biller").asString().equals(response.path("biller_id").asString())) {
                throw ProviderHttp.invalidResponse();
            }
            return true;
        }
        if (!response.path("number").isString() || !response.path("operator_id").isIntegralNumber() || !response.path("service").isString()) {
            return false;
        }
        if (!expectedKind.name().equals(response.path("service").asString()) || target != null
                && (!target.path("number").asString().equals(response.path("number").asString())
                || response.path("operator_id").asInt(-1) != target.path("operator").asInt())) {
            throw ProviderHttp.invalidResponse();
        }
        return true;
    }

    static long minor(JsonNode value) {
        try {
            if (value.isTextual() || value.isNumber()) {
                return new BigDecimal(value.asString()).movePointRight(2).longValueExact();
            }
        } catch (NumberFormatException | ArithmeticException ignored) {
            // A currency value with unsupported precision is unverified.
        }
        throw ProviderHttp.invalidResponse();
    }

    static String networkReference(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        String reference = value.asString("");
        if (reference.length() > 128 || reference.chars().anyMatch(Character::isISOControl)) {
            throw ProviderHttp.invalidResponse();
        }
        return reference.isBlank() ? null : reference;
    }
}
