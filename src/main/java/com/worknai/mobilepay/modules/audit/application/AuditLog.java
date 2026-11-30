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

    public void recordStaff(UUID actor, UUID subject, String action, String reasonCode) {
        jdbc.update("INSERT INTO audit_event (staff_actor_id, subject_id, action, reason_code) VALUES (?, ?, ?, ?)",
                actor, subject, action, reasonCode);
    }

    public void recordStaff(UUID actor, UUID subject, String action) {
        recordStaff(actor, subject, action, null);
    }

    public void record(UUID actor, UUID subject, String action) {
        jdbc.update("INSERT INTO audit_event (actor_id, subject_id, action) VALUES (?, ?, ?)", actor, subject, action);
    }
}
