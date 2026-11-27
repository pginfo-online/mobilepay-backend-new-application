package com.worknai.mobilepay.infrastructure.messaging;

import com.worknai.mobilepay.modules.payments.application.PaymentWorker;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration
@ConditionalOnProperty(name = "mobilepay.rabbit-enabled", havingValue = "true")
class PaymentOutbox {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentOutbox.class);
    private static final String WORK_QUEUE = "mobilepay.payment-events";
    private static final String DEAD_QUEUE = "mobilepay.payment-events.dead";
    private static final String EXCHANGE = "mobilepay.payments";
    private static final String DEAD_EXCHANGE = "mobilepay.payments.dead";
    private final PaymentWorker worker;
    private final RabbitTemplate rabbit;
    private final JdbcTemplate jdbc;

    PaymentOutbox(PaymentWorker worker, RabbitTemplate rabbit, JdbcTemplate jdbc) {
        this.worker = worker;
        this.rabbit = rabbit;
        this.jdbc = jdbc;
    }

    @Bean
    Declarables paymentTopology() {
        DirectExchange exchange = new DirectExchange(EXCHANGE);
        DirectExchange deadExchange = new DirectExchange(DEAD_EXCHANGE);
        Queue queue = QueueBuilder.durable(WORK_QUEUE).quorum().deadLetterExchange(DEAD_EXCHANGE)
                .deadLetterRoutingKey("payment").build();
        Queue dead = QueueBuilder.durable(DEAD_QUEUE).quorum().build();
        Binding workBinding = BindingBuilder.bind(queue).to(exchange).with("payment");
        Binding deadBinding = BindingBuilder.bind(dead).to(deadExchange).with("payment");
        return new Declarables(exchange, deadExchange, queue, dead, workBinding, deadBinding);
    }

    @Scheduled(fixedDelay = 1000, scheduler = "outboxScheduler")
    void publish() {
        for (int index = 0; index < 25; index++) {
            UUID token = UUID.randomUUID();
            var rows = jdbc.query("""
                    WITH due AS (
                        SELECT id FROM outbox_event WHERE published_at IS NULL AND run_at <= now()
                        ORDER BY run_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                    )
                    UPDATE outbox_event e SET lease_token = ?, run_at = now() + interval '30 seconds', attempt = e.attempt + 1
                    FROM due WHERE e.id = due.id RETURNING e.id, e.payment_id, e.event_type, e.attempt
                    """, (row, number) -> new Event(row.getLong(1), row.getObject(2, UUID.class), row.getString(3),
                    row.getInt(4)), token);
            if (rows.isEmpty()) {
                return;
            }
            Event event = rows.getFirst();
            if (!publish(event, token)) {
                return;
            }
        }
    }

    private boolean publish(Event event, UUID token) {
        var headers = new MessageProperties();
        headers.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        headers.setMessageId(Long.toString(event.id()));
        headers.setType(event.type());
        headers.setContentType(MessageProperties.CONTENT_TYPE_TEXT_PLAIN);
        CorrelationData correlation = new CorrelationData(token.toString());
        try {
            rabbit.send(EXCHANGE, "payment", new Message(event.payment().toString().getBytes(StandardCharsets.US_ASCII), headers),
                    correlation);
            if (correlation.getFuture().get(3, TimeUnit.SECONDS).ack() && correlation.getReturned() == null) {
                jdbc.update("UPDATE outbox_event SET published_at = now(), lease_token = NULL WHERE id = ? AND lease_token = ?",
                        event.id(), token);
                return true;
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return false;
        } catch (AmqpException | ExecutionException | TimeoutException ignored) {
            // Verification is driven by PostgreSQL even when RabbitMQ is unavailable.
        }
        LOG.warn("Payment event publish will retry. eventId={} attempt={}", event.id(), event.attempt());
        long seconds = Math.min(600, 5L << Math.min(event.attempt(), 7));
        jdbc.update("""
                UPDATE outbox_event SET run_at = now() + (? * interval '1 second'), lease_token = NULL
                WHERE id = ? AND lease_token = ?
                """, seconds, event.id(), token);
        return false;
    }

    @RabbitListener(queues = WORK_QUEUE, autoStartup = "${mobilepay.worker.enabled:true}")
    void wake(Message message) {
        UUID.fromString(new String(message.getBody(), StandardCharsets.US_ASCII));
        worker.dispatch();
    }

    @Bean
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler outboxScheduler() {
        var scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("mobilepay-outbox-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(25);
        return scheduler;
    }

    private record Event(long id, UUID payment, String type, int attempt) {}
}
