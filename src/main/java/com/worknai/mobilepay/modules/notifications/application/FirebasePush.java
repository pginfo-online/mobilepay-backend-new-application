package com.worknai.mobilepay.modules.notifications.application;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.worknai.mobilepay.config.FirebaseProperties;
import com.worknai.mobilepay.config.PayloadEncryption;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@ConditionalOnExpression("${mobilepay.firebase.enabled:false} and ${mobilepay.worker.enabled:true}")
class FirebasePush {
    private static final Logger LOG = LoggerFactory.getLogger(FirebasePush.class);
    private static final String APP_NAME = "mobilepay-push";
    private final JdbcTemplate jdbc;
    private final PayloadEncryption encryption;
    private final MeterRegistry meters;
    private final FirebaseMessaging messaging;

    FirebasePush(JdbcTemplate jdbc, PayloadEncryption encryption, MeterRegistry meters,
                 FirebaseProperties properties) throws IOException {
        this.jdbc = jdbc;
        this.encryption = encryption;
        this.meters = meters;
        GoogleCredentials credentials = loadCredentials(properties.credentialsPath());
        String projectId = properties.projectId();
        if (projectId.isBlank() && credentials instanceof ServiceAccountCredentials sac && sac.getProjectId() != null) {
            projectId = sac.getProjectId();
        }
        if (!projectId.matches("[a-z][a-z0-9-]{4,28}[a-z0-9]")) {
            throw new IllegalArgumentException("A Firebase project ID is required for push delivery");
        }
        FirebaseApp app = FirebaseApp.getApps().stream()
                .filter(existing -> APP_NAME.equals(existing.getName()))
                .findFirst()
                .orElse(null);
        if (app == null) {
            var options = FirebaseOptions.builder()
                    .setCredentials(credentials)
                    .setProjectId(projectId)
                    .setConnectTimeout(5_000)
                    .setReadTimeout(10_000)
                    .setWriteTimeout(5_000)
                    .build();
            app = FirebaseApp.initializeApp(options, APP_NAME);
        }
        this.messaging = FirebaseMessaging.getInstance(app);
    }

    private static GoogleCredentials loadCredentials(String credentialsPath) throws IOException {
        if (credentialsPath != null && !credentialsPath.isBlank()) {
            if (credentialsPath.startsWith("classpath:")) {
                String res = credentialsPath.substring("classpath:".length());
                try (InputStream in = new ClassPathResource(res).getInputStream()) {
                    return ServiceAccountCredentials.fromStream(in);
                }
            }
            Path direct = Path.of(credentialsPath);
            if (Files.isRegularFile(direct)) {
                try (InputStream in = Files.newInputStream(direct)) {
                    return ServiceAccountCredentials.fromStream(in);
                }
            }
            Path nested = Path.of("backend", credentialsPath);
            if (Files.isRegularFile(nested)) {
                try (InputStream in = Files.newInputStream(nested)) {
                    return ServiceAccountCredentials.fromStream(in);
                }
            }
        }
        return GoogleCredentials.getApplicationDefault();
    }

    @Bean
    ThreadPoolTaskScheduler notificationScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("mobilepay-push-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(25);
        return scheduler;
    }

    @Scheduled(fixedDelay = 5000, scheduler = "notificationScheduler")
    void deliver() {
        jdbc.update("""
                DELETE FROM notification_device d USING auth_session s
                WHERE s.id = d.session_id AND (s.revoked_at IS NOT NULL OR s.expires_at <= now())
                """);
        jdbc.update("""
                DELETE FROM notification_push n USING outbox_event e WHERE e.id = n.event_id
                AND e.created_at < now() - interval '24 hours'
                """);
        jdbc.update("""
                DELETE FROM user_notification_push n USING user_notification u WHERE u.id = n.notification_id
                AND u.created_at < now() - interval '24 hours'
                """);
        deliverPaymentPushes();
        deliverUserPushes();
    }

    private void deliverPaymentPushes() {
        for (int index = 0; index < 10; index++) {
            UUID lease = UUID.randomUUID();
            var jobs = jdbc.query("""
                    WITH due AS (
                        SELECT session_id, event_id FROM notification_push WHERE run_at <= now()
                        ORDER BY run_at, event_id LIMIT 1 FOR UPDATE SKIP LOCKED
                    )
                    UPDATE notification_push n SET lease = ?, run_at = now() + interval '90 seconds', attempt = n.attempt + 1
                    FROM due, notification_device d, auth_session s, outbox_event e, payment p
                    WHERE n.session_id = due.session_id AND n.event_id = due.event_id
                    AND d.session_id = n.session_id AND s.id = d.session_id AND e.id = n.event_id AND p.id = e.payment_id
                    AND s.revoked_at IS NULL AND s.expires_at > now()
                    RETURNING n.session_id, n.event_id, n.attempt, d.token_hash, d.encrypted_token,
                              e.payment_id, e.event_type, p.kind, p.amount_minor
                    """, (row, number) -> new PaymentJob(
                    row.getObject(1, UUID.class), row.getLong(2), row.getInt(3),
                    row.getString(4), row.getBytes(5), row.getObject(6, UUID.class),
                    row.getString(7), row.getString(8), row.getLong(9)), lease);
            if (jobs.isEmpty()) {
                return;
            }
            sendPayment(jobs.getFirst(), lease);
        }
    }

    private void deliverUserPushes() {
        for (int index = 0; index < 10; index++) {
            UUID lease = UUID.randomUUID();
            var jobs = jdbc.query("""
                    WITH due AS (
                        SELECT session_id, notification_id FROM user_notification_push WHERE run_at <= now()
                        ORDER BY run_at, notification_id LIMIT 1 FOR UPDATE SKIP LOCKED
                    )
                    UPDATE user_notification_push n SET lease = ?, run_at = now() + interval '90 seconds', attempt = n.attempt + 1
                    FROM due, notification_device d, auth_session s, user_notification u
                    WHERE n.session_id = due.session_id AND n.notification_id = due.notification_id
                    AND d.session_id = n.session_id AND s.id = d.session_id AND u.id = n.notification_id
                    AND s.revoked_at IS NULL AND s.expires_at > now()
                    RETURNING n.session_id, n.notification_id, n.attempt, d.token_hash, d.encrypted_token,
                              u.event_type, u.channel_id, u.title, u.body, u.deep_link, u.reference_id, u.reference_code
                    """, (row, number) -> new UserJob(
                    row.getObject(1, UUID.class), row.getLong(2), row.getInt(3),
                    row.getString(4), row.getBytes(5), row.getString(6), row.getString(7),
                    row.getString(8), row.getString(9), row.getString(10),
                    row.getObject(11, UUID.class), row.getString(12)), lease);
            if (jobs.isEmpty()) {
                return;
            }
            sendUserNotification(jobs.getFirst(), lease);
        }
    }

    private void sendPayment(PaymentJob job, UUID lease) {
        String token = new String(encryption.decrypt("push:" + job.session(), job.token()), StandardCharsets.UTF_8);
        String title = paymentTitle(job.kind(), job.status());
        String body = paymentBody(job.kind(), job.status(), job.amountMinor());
        var message = Message.builder().setToken(token)
                .setAndroidConfig(AndroidConfig.builder().setPriority(AndroidConfig.Priority.HIGH)
                        .setTtl(Duration.ofHours(1).toMillis()).build())
                .putData("type", "PAYMENT_UPDATE")
                .putData("channelId", "payment_updates")
                .putData("eventId", Long.toString(job.event()))
                .putData("sessionId", job.session().toString())
                .putData("transactionId", job.payment().toString())
                .putData("status", job.status())
                .putData("service", job.kind())
                .putData("title", title)
                .putData("body", body)
                .putData("deepLink", "mobilepay://transaction/" + job.payment())
                .build();
        try {
            messaging.send(message);
            finishPayment(job, lease, "sent");
        } catch (FirebaseMessagingException error) {
            handleError(error, job.session(), job.tokenHash(), job.attempt(),
                    () -> finishPayment(job, lease, "unregistered"),
                    () -> finishPayment(job, lease, "failed"),
                    backoff -> jdbc.update("""
                            UPDATE notification_push SET lease = NULL, run_at = now() + (? * interval '1 second')
                            WHERE session_id = ? AND event_id = ? AND lease = ?
                            """, backoff, job.session(), job.event(), lease));
        }
    }

    private void sendUserNotification(UserJob job, UUID lease) {
        String token = new String(encryption.decrypt("push:" + job.session(), job.token()), StandardCharsets.UTF_8);
        var builder = Message.builder().setToken(token)
                .setAndroidConfig(AndroidConfig.builder().setPriority(AndroidConfig.Priority.HIGH)
                        .setTtl(Duration.ofHours(2).toMillis()).build())
                .putData("type", job.eventType())
                .putData("channelId", job.channelId())
                .putData("notificationId", Long.toString(job.notificationId()))
                .putData("sessionId", job.session().toString())
                .putData("title", job.title())
                .putData("body", job.body());
        if (job.deepLink() != null) {
            builder.putData("deepLink", job.deepLink());
        }
        if (job.referenceId() != null) {
            builder.putData("referenceId", job.referenceId().toString());
        }
        if (job.referenceCode() != null) {
            builder.putData("referenceCode", job.referenceCode());
        }
        try {
            messaging.send(builder.build());
            finishUser(job, lease, "sent");
        } catch (FirebaseMessagingException error) {
            handleError(error, job.session(), job.tokenHash(), job.attempt(),
                    () -> finishUser(job, lease, "unregistered"),
                    () -> finishUser(job, lease, "failed"),
                    backoff -> jdbc.update("""
                            UPDATE user_notification_push SET lease = NULL, run_at = now() + (? * interval '1 second')
                            WHERE session_id = ? AND notification_id = ? AND lease = ?
                            """, backoff, job.session(), job.notificationId(), lease));
        }
    }

    private void handleError(FirebaseMessagingException error, UUID session, String tokenHash, int attempt,
                             Runnable onUnregistered, Runnable onFailed, java.util.function.LongConsumer onRetry) {
        var code = error.getMessagingErrorCode();
        if (code == MessagingErrorCode.UNREGISTERED || code == MessagingErrorCode.SENDER_ID_MISMATCH) {
            jdbc.update("DELETE FROM notification_device WHERE session_id = ? AND token_hash = ?",
                    session, tokenHash);
            onUnregistered.run();
        } else if (code == MessagingErrorCode.INVALID_ARGUMENT || attempt >= 8) {
            LOG.warn("FCM delivery permanently failed session={} code={} attempt={}", session, code, attempt);
            onFailed.run();
        } else {
            long jitter = Math.floorMod(session.hashCode() + attempt, 11);
            long backoff = Math.min(3600, (30L << Math.min(attempt, 6)) + jitter);
            onRetry.accept(backoff);
            meters.counter("mobilepay.push.delivery", "outcome", "retry").increment();
        }
    }

    private void finishPayment(PaymentJob job, UUID lease, String outcome) {
        jdbc.update("DELETE FROM notification_push WHERE session_id = ? AND event_id = ? AND lease = ?",
                job.session(), job.event(), lease);
        meters.counter("mobilepay.push.delivery", "outcome", outcome).increment();
    }

    private void finishUser(UserJob job, UUID lease, String outcome) {
        jdbc.update("DELETE FROM user_notification_push WHERE session_id = ? AND notification_id = ? AND lease = ?",
                job.session(), job.notificationId(), lease);
        meters.counter("mobilepay.push.delivery", "outcome", outcome).increment();
    }

    private static String paymentTitle(String kind, String status) {
        String service = switch (kind) {
            case "PREPAID" -> "Mobile recharge";
            case "DTH" -> "DTH recharge";
            case "BBPS" -> "Bill payment";
            case "GIFT" -> "Gift Me payment";
            default -> "MobilePay update";
        };
        return switch (status) {
            case "FUNDED" -> service + " confirmed";
            case "PENDING_PROVIDER" -> service + " in progress";
            case "SUCCESS" -> service + " successful";
            case "FAILED" -> service + " failed";
            case "REVERSED" -> service + " reversed";
            case "REFUND_PENDING" -> "Refund initiated";
            case "REFUNDED" -> "Refund completed";
            default -> service + " update";
        };
    }

    private static String paymentBody(String kind, String status, long amountMinor) {
        String amount = "₹" + BigDecimal.valueOf(amountMinor, 2).stripTrailingZeros().toPlainString();
        return switch (status) {
            case "FUNDED" -> "Payment of " + amount + " received and secured.";
            case "PENDING_PROVIDER" -> "Your " + amount + " order is being processed by the operator.";
            case "SUCCESS" -> "Your " + amount + " transaction completed successfully.";
            case "FAILED" -> "Your " + amount + " order could not be completed. Refund will follow.";
            case "REVERSED" -> "Your " + amount + " transaction was reversed. Refund is being processed.";
            case "REFUND_PENDING" -> "Refund of " + amount + " has been initiated to your payment source.";
            case "REFUNDED" -> "Refund of " + amount + " has been completed.";
            default -> "Tap to view the latest status for your " + amount + " transaction.";
        };
    }

    private record PaymentJob(UUID session, long event, int attempt, String tokenHash, byte[] token,
                              UUID payment, String status, String kind, long amountMinor) {}

    private record UserJob(UUID session, long notificationId, int attempt, String tokenHash, byte[] token,
                           String eventType, String channelId, String title, String body,
                           String deepLink, UUID referenceId, String referenceCode) {}
}
