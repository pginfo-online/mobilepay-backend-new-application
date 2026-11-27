package com.worknai.mobilepay.infrastructure.messaging;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class WorkflowMetrics {
    private final JdbcTemplate jdbc;
    private final AtomicLong due = new AtomicLong();
    private final AtomicLong outboxAge = new AtomicLong();
    private final AtomicLong reviews = new AtomicLong();

    WorkflowMetrics(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        Gauge.builder("mobilepay.payment.oldest.due.seconds", due, AtomicLong::get).register(meters);
        Gauge.builder("mobilepay.outbox.oldest.unpublished.seconds", outboxAge, AtomicLong::get).register(meters);
        Gauge.builder("mobilepay.reconciliation.open", reviews, AtomicLong::get).register(meters);
    }

    @Scheduled(fixedDelay = 30_000)
    void refresh() {
        due.set(jdbc.queryForObject("""
                SELECT coalesce(extract(epoch FROM now() - (
                    SELECT run_at FROM payment_work WHERE stage NOT IN ('DONE','REVIEW') AND run_at < now()
                    ORDER BY run_at LIMIT 1
                ))::bigint, 0)
                """, Long.class));
        outboxAge.set(jdbc.queryForObject("""
                SELECT coalesce(extract(epoch FROM now() - min(created_at))::bigint, 0)
                FROM outbox_event WHERE published_at IS NULL
                """, Long.class));
        reviews.set(jdbc.queryForObject("""
                SELECT count(*) FROM reconciliation_issue WHERE resolved_at IS NULL
                """, Long.class));
    }
}
