package com.worknai.mobilepay.modules.disputes.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import com.worknai.mobilepay.modules.payments.infrastructure.PaymentStore;
import com.worknai.mobilepay.modules.providers.application.ProviderCatalogue;
import com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Service
public class BillComplaints {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final PaymentStore payments;
    private final PayonclickClient provider;
    private final ProviderCatalogue catalogue;
    private final AuditLog audit;

    public BillComplaints(JdbcTemplate jdbc, TransactionTemplate transactions, PaymentStore payments,
                          PayonclickClient provider, ProviderCatalogue catalogue, AuditLog audit) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.payments = payments;
        this.provider = provider;
        this.catalogue = catalogue;
        this.audit = audit;
    }

    public Complaint raise(UUID owner, UUID paymentId, String key, String type, String description) {
        String hash = Crypto.sha256(Crypto.utf8(paymentId + "\n" + type + "\n" + description));
        var prior = find("idempotency_key", owner, key);
        if (prior.isPresent()) {
            return replay(prior.get(), hash);
        }
        var payment = payments.owned(owner, paymentId).orElseThrow(ApiException::missing);
        if (!payment.kind().isBill() || payment.status() != PaymentStatus.SUCCESS) {
            throw ApiException.conflict("COMPLAINT_REQUIRES_SUCCESSFUL_BILL_PAYMENT");
        }

        UUID id = UUID.randomUUID();
        Boolean inserted = transactions.execute(transaction -> {
            boolean created = jdbc.update("""
                    INSERT INTO bill_complaint (id, payment_id, owner_id, idempotency_key, request_hash, complaint_type, status)
                    VALUES (?, ?, ?, ?, ?, ?, 'SUBMITTING') ON CONFLICT (owner_id, idempotency_key) DO NOTHING
                    """, id, paymentId, owner, key, hash, type) == 1;
            if (created) {
                audit.record(owner, id, "BILL_COMPLAINT_STARTED");
            }
            return created;
        });
        if (!Boolean.TRUE.equals(inserted)) {
            return replay(find("idempotency_key", owner, key).orElseThrow(), hash);
        }

        try {
            JsonNode result = provider.raiseComplaint(Map.of("reference_id", payment.providerReference(),
                    "complaint_type", type, "description", description));
            String providerId = result.path("complaint_id").asString("");
            if (!providerId.matches(Inputs.IDENTIFIER) || !payment.providerReference().equals(result.path("reference_id").asString())) {
                return complete(id, "UNKNOWN", null);
            }
            return complete(id, "REGISTERED", providerId);
        } catch (ProviderFailure failure) {
            return complete(id, failure.unsent() || !failure.transientFailure() ? "REJECTED" : "UNKNOWN", null);
        }
    }

    public Complaint track(UUID owner, UUID id) {
        Row row = find("id", owner, id).orElseThrow(ApiException::missing);
        if (row.providerId() == null) {
            return row.publicView();
        }
        var providerStatus = catalogue.live(PayonclickClient.BBPS + "/complaint/" + row.providerId(), Map.of());
        if (!row.providerId().equals(providerStatus.path("complaint_id").asString())) {
            throw ApiException.unavailable("INVALID_PROVIDER_RESPONSE");
        }
        return new Complaint(row.id(), row.status(), providerStatus.path("complaint_status").asString(), row.providerId());
    }

    private Complaint replay(Row row, String hash) {
        if (!Crypto.equalsSecret(row.requestHash(), hash)) {
            throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED");
        }
        return row.publicView();
    }

    private Optional<Row> find(String column, UUID owner, Object value) {
        return jdbc.query("""
                SELECT id, request_hash, CASE WHEN status = 'SUBMITTING' AND created_at < now() - interval '2 minutes'
                    THEN 'UNKNOWN' ELSE status END, provider_complaint_id
                FROM bill_complaint WHERE owner_id = ? AND
                """ + column + " = ?", (row, index) ->
                new Row(row.getObject(1, UUID.class), row.getString(2), row.getString(3), row.getString(4)), owner, value)
                .stream().findFirst();
    }

    private Complaint complete(UUID id, String status, String reference) {
        jdbc.update("UPDATE bill_complaint SET status = ?, provider_complaint_id = ? WHERE id = ?", status, reference, id);
        return new Complaint(id, status, null, reference);
    }

    public record Complaint(UUID id, String status, String providerStatus, String providerComplaintId) {}
    private record Row(UUID id, String requestHash, String status, String providerId) {
        Complaint publicView() {
            return new Complaint(id, status, null, providerId);
        }
    }
}
