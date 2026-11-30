package com.worknai.mobilepay.modules.admin.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import com.worknai.mobilepay.modules.admin.persistence.AdminPayments;
import com.worknai.mobilepay.modules.disputes.application.DisputeGateway;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

@Service
public class GatewayDisputes {
    public static final String DISPUTE_ID = "disp_[A-Za-z0-9]{1,70}";
    private static final String CAPTURE_ID = "pay_[A-Za-z0-9]{1,70}";
    private static final String CODE = "[A-Za-z0-9_-]{1,80}";

    private final DisputeGateway gateway;
    private final AdminPayments payments;

    GatewayDisputes(DisputeGateway gateway, AdminPayments payments) {
        this.gateway = gateway;
        this.payments = payments;
    }

    public Page list(int limit, int skip) {
        try {
            var reply = gateway.disputes(limit, skip);
            var items = reply.path("items");
            if (!"collection".equals(reply.path("entity").asString()) || !items.isArray() || items.size() > limit) {
                throw ProviderHttp.invalidResponse();
            }
            List<String> captures = new ArrayList<>(items.size());
            for (var item : items) {
                captures.add(field(item, "payment_id", CAPTURE_ID));
            }
            var local = payments.byCaptureIds(captures);
            List<Dispute> disputes = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                String capture = captures.get(i);
                UUID paymentId = local.get(capture);
                if (paymentId != null) {
                    disputes.add(dispute(items.get(i), capture, paymentId));
                }
            }
            return new Page(List.copyOf(disputes), items.size() == limit ? skip + items.size() : null);
        } catch (ProviderFailure failure) {
            throw failure.onRead();
        }
    }

    public Dispute get(String id) {
        try {
            var reply = gateway.dispute(id);
            if (!id.equals(field(reply, "id", DISPUTE_ID))) {
                throw ProviderHttp.invalidResponse();
            }
            String capture = field(reply, "payment_id", CAPTURE_ID);
            UUID paymentId = payments.byCaptureIds(List.of(capture)).get(capture);
            if (paymentId == null) {
                throw ApiException.missing();
            }
            return dispute(reply, capture, paymentId);
        } catch (ProviderFailure failure) {
            throw failure.onRead();
        }
    }

    private Dispute dispute(JsonNode row, String capture, UUID paymentId) {
        if (!"dispute".equals(row.path("entity").asString()) || !"INR".equals(row.path("currency").asString())) {
            throw ProviderHttp.invalidResponse();
        }
        JsonNode deadline = row.path("respond_by");
        return new Dispute(field(row, "id", DISPUTE_ID), paymentId, capture, number(row.path("amount")),
                number(row.path("amount_deducted")), "INR", field(row, "status", CODE), field(row, "phase", CODE),
                field(row, "reason_code", CODE), date(row.path("created_at")),
                deadline.isNull() || deadline.isMissingNode() ? null : date(deadline));
    }

    private String field(JsonNode row, String name, String pattern) {
        var value = row.path(name);
        if (!value.isTextual() || !value.asString().matches(pattern)) {
            throw ProviderHttp.invalidResponse();
        }
        return value.asString();
    }

    private long number(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw ProviderHttp.invalidResponse();
        }
        return value.longValue();
    }

    private Instant date(JsonNode value) {
        long seconds = number(value);
        if (seconds > 253_402_300_799L) {
            throw ProviderHttp.invalidResponse();
        }
        return Instant.ofEpochSecond(seconds);
    }

    public record Dispute(String id, UUID paymentId, String captureId, long amountMinor, long deductedAmountMinor,
                          String currency, String status, String phase, String reasonCode, Instant createdAt,
                          Instant respondBy) {}
    public record Page(List<Dispute> items, Integer nextSkip) {}
}
