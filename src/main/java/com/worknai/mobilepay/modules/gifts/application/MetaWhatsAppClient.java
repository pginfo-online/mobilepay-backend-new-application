package com.worknai.mobilepay.modules.gifts.application;

import com.worknai.mobilepay.config.WhatsAppProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class MetaWhatsAppClient {
    private static final Logger LOG = LoggerFactory.getLogger(MetaWhatsAppClient.class);
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final WhatsAppProperties properties;
    private final MeterRegistry meters;
    private final RestClient http;
    private final boolean workerEnabled;

    public MetaWhatsAppClient(JdbcTemplate jdbc, ObjectMapper mapper, WhatsAppProperties properties,
                              MeterRegistry meters, @Value("${mobilepay.worker.enabled:true}") boolean workerEnabled) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.properties = properties;
        this.meters = meters;
        this.workerEnabled = workerEnabled;
        var jdk = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        var factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder()
                .baseUrl(properties.baseUrl().toString())
                .requestFactory(factory)
                .build();
    }

    public void enqueueTemplate(UUID giftId, String recipientPhoneE164, String templateName,
                                List<String> bodyParams, List<String> urlButtonParams) {
        Map<String, Object> payload = buildTemplatePayload(recipientPhoneE164, templateName, bodyParams, urlButtonParams);
        String json = mapper.writeValueAsString(payload);
        String initialStatus = properties.configured() ? "PENDING" : "SKIPPED";
        jdbc.update("""
                INSERT INTO whatsapp_dispatch (gift_id, recipient_phone, template_name, language_code, payload_json, status)
                VALUES (?, ?, ?, 'en', CAST(? AS jsonb), ?)
                """, giftId, recipientPhoneE164, templateName, json, initialStatus);
    }

    @Scheduled(fixedDelay = 4000, scheduler = "notificationScheduler")
    void dispatchPending() {
        if (!workerEnabled || !properties.configured()) {
            return;
        }
        for (int i = 0; i < 10; i++) {
            UUID lease = UUID.randomUUID();
            var jobs = jdbc.query("""
                    WITH due AS (
                        SELECT id FROM whatsapp_dispatch
                        WHERE status = 'PENDING' AND run_at <= now() AND (lease IS NULL OR updated_at < now() - interval '2 minutes')
                        ORDER BY run_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                    )
                    UPDATE whatsapp_dispatch w
                    SET lease = ?, attempt = w.attempt + 1, updated_at = now()
                    FROM due WHERE w.id = due.id
                    RETURNING w.id, w.template_name, w.attempt, w.payload_json::text
                    """, (row, idx) -> new DispatchJob(
                    row.getLong(1), row.getString(2), row.getInt(3), row.getString(4)), lease);
            if (jobs.isEmpty()) {
                return;
            }
            send(jobs.getFirst(), lease);
        }
    }

    private void send(DispatchJob job, UUID lease) {
        String path = "/" + properties.apiVersion() + "/" + properties.phoneNumberId() + "/messages";
        try {
            String responseBody = http.post()
                    .uri(path)
                    .header("Authorization", "Bearer " + properties.accessToken())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(job.payloadJson())
                    .retrieve()
                    .body(String.class);
            String messageId = null;
            if (responseBody != null && !responseBody.isBlank()) {
                JsonNode root = mapper.readTree(responseBody);
                messageId = root.path("messages").path(0).path("id").asString(null);
            }
            jdbc.update("""
                    UPDATE whatsapp_dispatch
                    SET status = 'SENT', provider_message_id = ?, lease = NULL, updated_at = now()
                    WHERE id = ? AND lease = ?
                    """, messageId, job.id(), lease);
            meters.counter("mobilepay.whatsapp.delivery", "template", job.templateName(), "outcome", "sent").increment();
        } catch (RestClientResponseException ex) {
            int code = ex.getStatusCode().value();
            String err = truncate(ex.getResponseBodyAsString(), 240);
            boolean retryable = code == 429 || code >= 500;
            handleFailure(job, lease, retryable, "HTTP " + code + ": " + err);
        } catch (RestClientException ex) {
            handleFailure(job, lease, true, truncate(ex.getMessage(), 240));
        }
    }

    private void handleFailure(DispatchJob job, UUID lease, boolean retryable, String reason) {
        if (!retryable || job.attempt() >= 6) {
            LOG.warn("WhatsApp dispatch failed permanently id={} template={} reason={}", job.id(), job.templateName(), reason);
            jdbc.update("""
                    UPDATE whatsapp_dispatch
                    SET status = 'FAILED', last_error = ?, lease = NULL, updated_at = now()
                    WHERE id = ? AND lease = ?
                    """, reason, job.id(), lease);
            meters.counter("mobilepay.whatsapp.delivery", "template", job.templateName(), "outcome", "failed").increment();
            return;
        }
        long backoff = Math.min(1800, 30L << Math.min(job.attempt(), 5));
        jdbc.update("""
                UPDATE whatsapp_dispatch
                SET last_error = ?, lease = NULL, run_at = now() + (? * interval '1 second'), updated_at = now()
                WHERE id = ? AND lease = ?
                """, reason, backoff, job.id(), lease);
        meters.counter("mobilepay.whatsapp.delivery", "template", job.templateName(), "outcome", "retry").increment();
    }

    Map<String, Object> buildTemplatePayload(String recipientPhoneE164, String templateName,
                                             List<String> bodyParams, List<String> urlButtonParams) {
        String to = recipientPhoneE164.startsWith("+") ? recipientPhoneE164.substring(1) : recipientPhoneE164;
        var components = new ArrayList<Map<String, Object>>();
        if (bodyParams != null && !bodyParams.isEmpty()) {
            var params = bodyParams.stream()
                    .map(p -> Map.<String, Object>of("type", "text", "text", sanitizeParam(p)))
                    .toList();
            components.add(Map.of("type", "body", "parameters", params));
        }
        if (urlButtonParams != null && !urlButtonParams.isEmpty()) {
            var params = urlButtonParams.stream()
                    .map(p -> Map.<String, Object>of("type", "text", "text", sanitizeParam(p)))
                    .toList();
            components.add(Map.of("type", "button", "sub_type", "url", "index", "0", "parameters", params));
        }
        var template = new LinkedHashMap<String, Object>();
        template.put("name", templateName);
        template.put("language", Map.of("code", "en"));
        if (!components.isEmpty()) {
            template.put("components", components);
        }
        return Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "template",
                "template", template
        );
    }

    public String publicGiftUrl(String giftCode) {
        return properties.giftBaseUrl() + "/gift/" + giftCode;
    }

    private static String sanitizeParam(String value) {
        if (value == null) {
            return "-";
        }
        String cleaned = value.replaceAll("[\\r\\n\\t]+", " ").replaceAll(" {2,}", " ").strip();
        return cleaned.isEmpty() ? "-" : cleaned;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private record DispatchJob(long id, String templateName, int attempt, String payloadJson) {}
}
