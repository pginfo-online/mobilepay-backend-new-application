package com.worknai.mobilepay.modules.notifications.application;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.worknai.mobilepay.config.PayloadEncryption;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@ConditionalOnExpression("${mobilepay.firebase.enabled:false} and ${mobilepay.worker.enabled:true}")
class FirebasePush {
    private final JdbcTemplate jdbc;
    private final PayloadEncryption encryption;
    private final MeterRegistry meters;
    private final FirebaseMessaging messaging;

    FirebasePush(JdbcTemplate jdbc, PayloadEncryption encryption, MeterRegistry meters,
                 @Value("${mobilepay.firebase.project-id}") String project) throws IOException {
        if (!project.matches("[a-z][a-z0-9-]{4,28}[a-z0-9]")) {
            throw new IllegalArgumentException("A Firebase project ID is required for push delivery");
        }
        this.jdbc = jdbc;
        this.encryption = encryption;
        this.meters = meters;
        var options = FirebaseOptions.builder().setCredentials(GoogleCredentials.getApplicationDefault())
                .setProjectId(project).setConnectTimeout(5_000).setReadTimeout(10_000).setWriteTimeout(5_000).build();
        this.messaging = FirebaseMessaging.getInstance(FirebaseApp.initializeApp(options, "mobilepay-push"));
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
        for (int index = 0; index < 10; index++) {
            UUID lease = UUID.randomUUID();
            var jobs = jdbc.query("""
                    WITH due AS (
                        SELECT session_id, event_id FROM notification_push WHERE run_at <= now()
                        ORDER BY run_at, event_id LIMIT 1 FOR UPDATE SKIP LOCKED
                    )
                    UPDATE notification_push n SET lease = ?, run_at = now() + interval '90 seconds', attempt = n.attempt + 1
                    FROM due, notification_device d, auth_session s, outbox_event e
                    WHERE n.session_id = due.session_id AND n.event_id = due.event_id
                    AND d.session_id = n.session_id AND s.id = d.session_id AND e.id = n.event_id
                    AND s.revoked_at IS NULL AND s.expires_at > now()
                    RETURNING n.session_id, n.event_id, n.attempt, d.token_hash, d.encrypted_token, e.payment_id
                    """, (row, number) -> new Job(row.getObject(1, UUID.class), row.getLong(2),
                    row.getInt(3), row.getString(4), row.getBytes(5), row.getObject(6, UUID.class)), lease);
            if (jobs.isEmpty()) {
                return;
            }
            send(jobs.getFirst(), lease);
        }
    }

    private void send(Job job, UUID lease) {
        String token = new String(encryption.decrypt("push:" + job.session(), job.token()), StandardCharsets.UTF_8);
        var message = Message.builder().setToken(token)
                .setAndroidConfig(AndroidConfig.builder().setPriority(AndroidConfig.Priority.HIGH)
                        .setTtl(Duration.ofHours(1).toMillis()).build())
                .putData("eventId", Long.toString(job.event()))
                .putData("sessionId", job.session().toString())
                .putData("transactionId", job.payment().toString())
                .build();
        try {
            messaging.send(message);
            finish(job, lease, "sent");
        } catch (FirebaseMessagingException error) {
            var code = error.getMessagingErrorCode();
            if (code == MessagingErrorCode.UNREGISTERED || code == MessagingErrorCode.SENDER_ID_MISMATCH) {
                jdbc.update("DELETE FROM notification_device WHERE session_id = ? AND token_hash = ?",
                        job.session(), job.tokenHash());
                finish(job, lease, "unregistered");
            } else if (code == MessagingErrorCode.INVALID_ARGUMENT || job.attempt() >= 8) {
                finish(job, lease, "failed");
            } else {
                long backoff = Math.min(3600, 60L << Math.min(job.attempt(), 6));
                jdbc.update("""
                        UPDATE notification_push SET lease = NULL, run_at = now() + (? * interval '1 second')
                        WHERE session_id = ? AND event_id = ? AND lease = ?
                        """, backoff, job.session(), job.event(), lease);
                meters.counter("mobilepay.push.delivery", "outcome", "retry").increment();
            }
        }
    }

    private void finish(Job job, UUID lease, String outcome) {
        jdbc.update("DELETE FROM notification_push WHERE session_id = ? AND event_id = ? AND lease = ?",
                job.session(), job.event(), lease);
        meters.counter("mobilepay.push.delivery", "outcome", outcome).increment();
    }

    private record Job(UUID session, long event, int attempt, String tokenHash, byte[] token, UUID payment) {}
}
