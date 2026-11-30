package com.worknai.mobilepay.modules.notifications.application;

import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.config.PayloadEncryption;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
class RecoveryMailWorker {
    private final JdbcTemplate jdbc;
    private final PayloadEncryption encryption;
    private final ObjectMapper mapper;
    private final MobilePayProperties config;
    private final ObjectProvider<JavaMailSender> mail;

    RecoveryMailWorker(JdbcTemplate jdbc, PayloadEncryption encryption, ObjectMapper mapper, MobilePayProperties config,
                       ObjectProvider<JavaMailSender> mail) {
        this.jdbc = jdbc;
        this.encryption = encryption;
        this.mapper = mapper;
        this.config = config;
        this.mail = mail;
    }

    @Scheduled(fixedDelay = 5000)
    void send() {
        if (!config.worker().enabled() || config.mailFrom().isBlank()) {
            return;
        }
        JavaMailSender sender = mail.getIfAvailable();
        if (sender == null) {
            return;
        }
        var claimed = jdbc.query("""
                WITH due AS (
                    SELECT id FROM recovery_mail WHERE run_at <= now() AND expires_at > now() AND attempt < 4
                    ORDER BY run_at LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE recovery_mail m SET run_at = now() + (interval '1 minute' * (m.attempt + 1)), attempt = m.attempt + 1
                FROM due WHERE m.id = due.id RETURNING m.id, m.encrypted_message
                """, (row, index) -> new Message(row.getObject(1, UUID.class), row.getBytes(2)));
        if (claimed.isEmpty()) {
            return;
        }
        Message item = claimed.getFirst();
        var payload = mapper.readTree(encryption.decrypt("recovery:" + item.id(), item.encrypted()));
        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(payload.path("recipient").asString());
        message.setFrom(config.mailFrom());
        boolean verification = "VERIFY".equals(payload.path("purpose").asString());
        message.setSubject(verification ? "Verify your MobilePay email" : "MobilePay password recovery");
        String action = verification ? "verify your email" : "reset your password";
        message.setText("Use this code in MobilePay to " + action + " within 15 minutes.\n\n"
                + payload.path("token").asString() + "\n\nIf you did not request this email, you can ignore it.");
        try {
            sender.send(message);
            jdbc.update("DELETE FROM recovery_mail WHERE id = ?", item.id());
        } catch (org.springframework.mail.MailException ignored) {
            // This notice can be retried with the same expiring, single-use code.
        }
    }

    @Scheduled(fixedDelay = 60_000)
    void purgeExpiredCredentials() {
        if (!config.worker().enabled()) {
            return;
        }
        jdbc.update("DELETE FROM phone_challenge WHERE phone IN (SELECT phone FROM phone_challenge WHERE touched_at < now() - interval '10 minutes' LIMIT 1000) AND touched_at < now() - interval '10 minutes'");
        jdbc.update("DELETE FROM recovery_mail WHERE expires_at <= now()");
        jdbc.update("DELETE FROM recovery_token WHERE expires_at <= now()");
        jdbc.update("""
                UPDATE bill_context SET encrypted_context = NULL WHERE id IN (
                    SELECT id FROM bill_context WHERE expires_at <= now() AND encrypted_context IS NOT NULL
                    ORDER BY expires_at LIMIT 1000
                )
                """);
        jdbc.update("""
                DELETE FROM auth_session WHERE id IN (
                  SELECT id FROM auth_session WHERE expires_at <= now() OR revoked_at < now() - interval '1 day' LIMIT 1000
                )
                """);
    }

    private record Message(UUID id, byte[] encrypted) {}
}
