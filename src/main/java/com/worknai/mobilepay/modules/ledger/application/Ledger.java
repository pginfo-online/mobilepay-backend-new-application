package com.worknai.mobilepay.modules.ledger.application;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Ledger {
    private final JdbcTemplate jdbc;

    public Ledger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void post(UUID payment, String event, String debit, String credit, long amountMinor) {
        jdbc.update("""
                INSERT INTO ledger_journal (payment_id, event_type, debit_account, credit_account, amount_minor)
                VALUES (?, ?, ?, ?, ?)
                """, payment, event, debit, credit, amountMinor);
    }
}
