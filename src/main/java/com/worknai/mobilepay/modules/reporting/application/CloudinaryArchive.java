package com.worknai.mobilepay.modules.reporting.application;

import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import java.time.Clock;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

@Component
class CloudinaryArchive {
    private final MobilePayProperties config;
    private final ProviderHttp.Transport transport;
    private final Clock clock;
    private final JdbcTemplate jdbc;

    CloudinaryArchive(MobilePayProperties config, ProviderHttp.Transport transport, Clock clock, JdbcTemplate jdbc) {
        this.config = config;
        this.transport = transport;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelay = 5000, scheduler = "receiptScheduler")
    void upload() {
        if (!config.worker().enabled() || !config.cloudinary().configured()) {
            return;
        }
        UUID lease = UUID.randomUUID();
        var jobs = jdbc.query("""
                WITH due AS (
                    SELECT payment_id FROM receipt_archive WHERE archived_at IS NULL AND attempt < 8 AND run_at <= now()
                    ORDER BY run_at, payment_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE receipt_archive r SET run_at = now() + interval '5 minutes' * (r.attempt + 1),
                    attempt = r.attempt + 1, lease_token = ?
                FROM due WHERE r.payment_id = due.payment_id RETURNING r.payment_id, r.encrypted_receipt
                """, (row, index) -> new Job(row.getObject(1, UUID.class), row.getBytes(2)), lease);
        if (jobs.isEmpty()) {
            return;
        }
        Job job = jobs.getFirst();
        String asset = send(job);
        if (asset != null) {
            jdbc.update("""
                    UPDATE receipt_archive SET cloud_asset_id = ?, archived_at = now(), encrypted_receipt = NULL, lease_token = NULL
                    WHERE payment_id = ? AND lease_token = ?
                    """, asset, job.payment(), lease);
        }
    }

    private String send(Job job) {
        var cloud = config.cloudinary();
        var fields = new TreeMap<String, String>();
        String publicId = "mobilepay-receipts/" + job.payment() + ".bin";
        fields.put("overwrite", "true");
        fields.put("public_id", publicId);
        fields.put("timestamp", Long.toString(clock.instant().getEpochSecond()));
        fields.put("type", "authenticated");
        String canonical = fields.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining("&"));
        var body = new org.springframework.util.LinkedMultiValueMap<String, Object>();
        fields.forEach(body::add);
        body.add("api_key", cloud.key());
        body.add("signature", Crypto.sha256(Crypto.utf8(canonical + cloud.secret())));
        body.add("file", new org.springframework.core.io.ByteArrayResource(job.encryptedReceipt()) {
            @Override
            public String getFilename() {
                return "receipt.bin";
            }
        });
        try {
            return transport.client().post().uri("https://api.cloudinary.com/v1_1/{cloud}/raw/upload", cloud.name())
                    .contentType(org.springframework.http.MediaType.MULTIPART_FORM_DATA).body(body)
                    .exchange((request, response) -> {
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            return null;
                        }
                        byte[] bytes = response.getBody().readNBytes(32_769);
                        if (bytes.length > 32_768) {
                            return null;
                        }
                        var reply = transport.mapper().readTree(bytes);
                        String asset = reply.path("asset_id").asString("");
                        if (!asset.matches("[a-f0-9]{32}") || !publicId.equals(reply.path("public_id").asString())
                                || !"authenticated".equals(reply.path("type").asString())) {
                            return null;
                        }
                        return asset;
                    });
        } catch (RestClientException | tools.jackson.core.JacksonException ignored) {
            return null;
        }
    }

    private record Job(UUID payment, byte[] encryptedReceipt) {}
}
