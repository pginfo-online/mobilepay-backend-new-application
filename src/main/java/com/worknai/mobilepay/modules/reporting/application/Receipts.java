package com.worknai.mobilepay.modules.reporting.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.payments.domain.PaymentStatus;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class Receipts {
    private final MobilePayProperties properties;
    private final PayloadEncryption encryption;
    private final ObjectMapper mapper;
    private final JdbcTemplate jdbc;

    public Receipts(MobilePayProperties properties, PayloadEncryption encryption, ObjectMapper mapper, JdbcTemplate jdbc) {
        this.properties = properties;
        this.encryption = encryption;
        this.mapper = mapper;
        this.jdbc = jdbc;
    }

    public Receipt from(Payment payment) {
        if (payment.status() != PaymentStatus.SUCCESS) {
            throw ApiException.conflict("RECEIPT_UNAVAILABLE");
        }
        Instant fulfilledAt = jdbc.queryForObject("""
                SELECT booked_at FROM ledger_journal WHERE payment_id = ? AND event_type = 'FULFILLMENT'
                """, (row, index) -> row.getTimestamp(1).toInstant(), payment.id());
        return new Receipt(payment.id(), payment.kind().name(), payment.amountMinor(), "INR",
                payment.providerReference(), payment.networkReference(), fulfilledAt);
    }

    public void archive(Payment payment) {
        if (properties.cloudinary().configured()) {
            byte[] data = encryption.encrypt("receipt:" + payment.id(), mapper.writeValueAsBytes(from(payment)));
            jdbc.update("INSERT INTO receipt_archive (payment_id, encrypted_receipt) VALUES (?, ?)", payment.id(), data);
        }
    }

    public record Receipt(UUID transactionId, String service, long amountMinor, String currency,
                          String providerReference, String networkReference, Instant fulfilledAt) {}
}
