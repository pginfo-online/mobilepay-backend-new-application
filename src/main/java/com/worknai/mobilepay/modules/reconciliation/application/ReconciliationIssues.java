package com.worknai.mobilepay.modules.reconciliation.application;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ReconciliationIssues {
    private final JdbcTemplate jdbc;

    public ReconciliationIssues(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void open(UUID payment, String code) {
        jdbc.update("""
                INSERT INTO reconciliation_issue (payment_id, code) VALUES (?, ?)
                ON CONFLICT (payment_id, code) DO UPDATE SET last_seen_at = now(), resolved_at = NULL
                """, payment, code);
    }

    public void resolve(UUID payment, String code) {
        jdbc.update("UPDATE reconciliation_issue SET resolved_at = now() WHERE payment_id = ? AND code = ?",
                payment, code);
    }
}
