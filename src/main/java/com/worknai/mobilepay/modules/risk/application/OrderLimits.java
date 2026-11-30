package com.worknai.mobilepay.modules.risk.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.config.MobilePayProperties;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class OrderLimits {
    private final JdbcTemplate jdbc;
    private final MobilePayProperties config;

    public OrderLimits(JdbcTemplate jdbc, MobilePayProperties config) {
        this.jdbc = jdbc;
        this.config = config;
    }

    public void lockCustomer(UUID owner) {
        Boolean verified = jdbc.queryForObject("SELECT email_verified_at IS NOT NULL FROM customer_account WHERE id = ? FOR UPDATE",
                Boolean.class, owner);
        if (config.requireVerifiedEmail() && !Boolean.TRUE.equals(verified)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "EMAIL_VERIFICATION_REQUIRED");
        }
    }

    public void check(UUID owner, long amount) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT orders_restricted FROM customer_account WHERE id = ?",
                Boolean.class, owner))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_ORDERS_RESTRICTED");
        }
        var usage = jdbc.queryForObject("""
                SELECT count(*) AS orders, coalesce(sum(amount_minor), 0) AS total
                FROM payment WHERE owner_id = ? AND created_at > now() - interval '24 hours'
                """, (row, number) -> new Usage(row.getLong("orders"), row.getBigDecimal("total").longValueExact()), owner);
        if (usage.orders() >= config.risk().dailyOrderLimit() || amount > config.risk().dailyAmountLimitMinor() - usage.total()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "DAILY_PAYMENT_LIMIT");
        }
    }

    private record Usage(long orders, long total) {}
}
