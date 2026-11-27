package com.worknai.mobilepay.modules.audit.application;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AuditLog {
    private final JdbcTemplate jdbc;

    public AuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(UUID actor, UUID subject, String action) {
        jdbc.update("INSERT INTO audit_event (actor_id, subject_id, action) VALUES (?, ?, ?)", actor, subject, action);
    }
}
