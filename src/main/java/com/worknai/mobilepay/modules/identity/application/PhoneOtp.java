package com.worknai.mobilepay.modules.identity.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.config.SmsProperties;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import com.worknai.mobilepay.security.CustomerPrincipal;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PhoneOtp {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final SmsProperties config;
    private final RateLimits limits;
    private final OtpSms sms;
    private final IdentityService identity;
    private final AuditLog audit;

    PhoneOtp(JdbcTemplate jdbc, SmsProperties config, RateLimits limits, OtpSms sms, IdentityService identity, AuditLog audit) {
        this.jdbc = jdbc;
        this.config = config;
        this.limits = limits;
        this.sms = sms;
        this.identity = identity;
        this.audit = audit;
    }

    public Challenge request(String phone, String ip, CustomerPrincipal linking) {
        if (!config.enabled()) throw ApiException.unavailable("SMS_UNAVAILABLE");
        if (linking != null && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT phone IS NULL AND email_verified_at IS NOT NULL FROM customer_account WHERE id = ?
                """, Boolean.class, linking.id()))) {
            throw ApiException.conflict("PHONE_LINK_UNAVAILABLE");
        }
        limits.count("otp-send-ip", ip, 30, 3_600_000);
        limits.count("otp-resend", phone, 1, config.cooldownSeconds() * 1000L);
        limits.count("otp-send-hour", phone, 5, 3_600_000);
        limits.count("otp-send-day", phone, 10, 86_400_000);
        limits.count("otp-send-total", "gateway", config.hourlyLimit(), 3_600_000);

        UUID id = UUID.randomUUID();
        int length = config.codeLength();
        String code = String.format(Locale.ROOT, "%0" + length + "d", RANDOM.nextInt(length == 6 ? 1_000_000 : 10_000));
        // Reserve without holding a database connection while waiting on the gateway.
        jdbc.update("""
                INSERT INTO phone_challenge (phone, pending_id, expires_at) VALUES (?, ?, now())
                ON CONFLICT (phone) DO UPDATE SET pending_id = excluded.pending_id, touched_at = now()
                """, phone, id);
        try {
            sms.send(phone, code);
        } catch (ApiException failure) {
            jdbc.update("UPDATE phone_challenge SET pending_id = NULL WHERE phone = ? AND pending_id = ?", phone, id);
            throw failure;
        }
        int active = jdbc.update("""
                UPDATE phone_challenge SET challenge_id = ?, code_mac = ?, link_session = ?, pending_id = NULL,
                    attempts_left = 3, expires_at = now() + interval '5 minutes', touched_at = now()
                WHERE phone = ? AND pending_id = ?
                """, id, mac(id, code), linking == null ? null : linking.sessionId(), phone, id);
        if (active == 0) throw ApiException.conflict("OTP_SUPERSEDED");
        return new Challenge(id, 300, config.cooldownSeconds(), length);
    }

    @Transactional
    public Optional<IdentityService.Tokens> login(UUID id, String code, String device) {
        var verified = verify(id, code, null);
        if (verified.isEmpty()) return Optional.empty();
        String phone = verified.get();
        UUID candidate = UUID.randomUUID();
        int created = jdbc.update("""
                INSERT INTO customer_account (id, phone, display_name) VALUES (?, ?, 'MobilePay customer')
                ON CONFLICT (phone) DO NOTHING
                """, candidate, phone);
        UUID owner = created == 1 ? candidate : jdbc.queryForObject(
                "SELECT id FROM customer_account WHERE phone = ?", UUID.class, phone);
        if (created == 1) audit.record(owner, owner, "ACCOUNT_REGISTERED");
        return Optional.of(identity.startSession(owner, device));
    }

    @Transactional
    public boolean link(UUID id, String code, CustomerPrincipal user) {
        var phone = verify(id, code, user.sessionId());
        if (phone.isEmpty()) return false;
        try {
            int updated = jdbc.update("""
                    UPDATE customer_account SET phone = ? WHERE id = ? AND phone IS NULL AND email_verified_at IS NOT NULL
                    """, phone.get(), user.id());
            if (updated == 0) throw ApiException.conflict("PHONE_LINK_UNAVAILABLE");
        } catch (DuplicateKeyException taken) {
            throw ApiException.conflict("PHONE_ALREADY_LINKED");
        }
        audit.record(user.id(), user.id(), "PHONE_LINKED");
        return true;
    }

    private Optional<String> verify(UUID id, String code, UUID linkSession) {
        if (!config.enabled()) throw ApiException.unavailable("SMS_UNAVAILABLE");
        // Returning an empty result lets the transaction commit a failed attempt.
        var attempts = jdbc.query("""
                UPDATE phone_challenge SET attempts_left = attempts_left - 1
                WHERE challenge_id = ? AND link_session IS NOT DISTINCT FROM ? AND expires_at > clock_timestamp()
                    AND attempts_left > 0
                RETURNING phone, code_mac
                """, (r, n) -> new Attempt(r.getString(1), r.getString(2)), id, linkSession);
        if (attempts.isEmpty()) return Optional.empty();
        var attempt = attempts.getFirst();
        limits.count("otp-check-hour", attempt.phone(), 10, 3_600_000);
        if (!Crypto.equalsSecret(attempt.mac(), mac(id, code))) return Optional.empty();
        jdbc.update("UPDATE phone_challenge SET challenge_id = NULL, code_mac = NULL, attempts_left = 0 WHERE challenge_id = ?", id);
        return Optional.of(attempt.phone());
    }

    private String mac(UUID challenge, String code) {
        return Crypto.hmac(config.otpKey(), Crypto.utf8("phone-otp:" + challenge + ":" + code));
    }

    public record Challenge(UUID challengeId, int expiresInSeconds, int resendAfterSeconds, int codeLength) {}
    private record Attempt(String phone, String mac) {}
}
