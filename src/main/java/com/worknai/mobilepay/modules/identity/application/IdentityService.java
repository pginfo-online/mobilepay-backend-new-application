package com.worknai.mobilepay.modules.identity.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.security.CustomerPrincipal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class IdentityService {
    private static final Duration ACCESS_LIFETIME = Duration.ofMinutes(10);
    private static final Duration SESSION_LIFETIME = Duration.ofDays(30);
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final Clock clock;
    private final AuditLog audit;
    private final MobilePayProperties config;
    private final PayloadEncryption encryption;
    private final ObjectMapper mapper;
    private final String dummyHash;

    public IdentityService(JdbcTemplate jdbc, PasswordEncoder encoder, Clock clock, AuditLog audit,
                           MobilePayProperties config, PayloadEncryption encryption, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.clock = clock;
        this.audit = audit;
        this.config = config;
        this.encryption = encryption;
        this.mapper = mapper;
        this.dummyHash = encoder.encode(Crypto.token());
    }

    @Transactional
    public void register(String email, String password, String displayName) {
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO customer_account (id, email, password_hash, display_name) VALUES (?, ?, ?, ?)
                ON CONFLICT (email) DO NOTHING
                """, id, email, encoder.encode(password), displayName.strip());
        if (inserted == 1) {
            audit.record(id, id, "ACCOUNT_REGISTERED");
        }
    }

    @Transactional
    public Tokens login(String email, String password, String device) {
        var account = jdbc.query("SELECT id, password_hash FROM customer_account WHERE email = ? FOR UPDATE",
                (row, index) -> new Account(row.getObject(1, UUID.class), row.getString(2)), email)
                .stream().findFirst().orElse(null);
        boolean matches = encoder.matches(password, account == null || account.passwordHash() == null ? dummyHash : account.passwordHash());
        if (!matches || account == null || account.passwordHash() == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
        }
        return startSession(account.id(), device);
    }

    Tokens startSession(UUID owner, String device) {
        UUID session = UUID.randomUUID();
        Instant expiry = clock.instant().plus(SESSION_LIFETIME);
        jdbc.update("INSERT INTO auth_session (id, owner_id, device_name, expires_at) VALUES (?, ?, ?, ?)",
                session, owner, device.strip(), Timestamp.from(expiry));
        audit.record(owner, session, "SESSION_STARTED");
        return issue(owner, session, expiry);
    }

    @Transactional
    public Optional<Tokens> refresh(String token) {
        String hash = hash(token);
        var session = jdbc.query("""
                SELECT s.id, s.owner_id, s.expires_at, t.used_at
                FROM auth_token t JOIN auth_session s ON t.session_id = s.id
                WHERE t.hash = ? AND t.kind = 'REFRESH' AND s.revoked_at IS NULL
                  AND s.expires_at > now() AND t.expires_at > now() FOR UPDATE OF s, t
                """, (row, index) -> new Refresh(row.getObject(1, UUID.class), row.getObject(2, UUID.class),
                row.getTimestamp(3).toInstant(), row.getTimestamp(4) != null), hash).stream().findFirst();
        if (session.isEmpty()) {
            return Optional.empty();
        }
        Refresh active = session.get();
        if (active.used()) {
            revoke(active.owner(), active.id(), "REFRESH_TOKEN_REUSED");
            return Optional.empty();
        }
        jdbc.update("UPDATE auth_token SET used_at = now() WHERE hash = ?", hash);
        jdbc.update("DELETE FROM auth_token WHERE session_id = ? AND kind = 'ACCESS'", active.id());
        return Optional.of(issue(active.owner(), active.id(), active.expires()));
    }

    public Optional<CustomerPrincipal> authenticate(String token) {
        if (!token.matches("[A-Za-z0-9_-]{43}")) {
            return Optional.empty();
        }
        return jdbc.query("""
                SELECT s.owner_id, s.id, a.role FROM auth_token t
                JOIN auth_session s ON s.id = t.session_id JOIN customer_account a ON a.id = s.owner_id
                WHERE t.hash = ? AND t.kind = 'ACCESS' AND t.expires_at > now()
                  AND s.expires_at > now() AND s.revoked_at IS NULL
                """, (row, index) -> new CustomerPrincipal(row.getObject(1, UUID.class),
                row.getObject(2, UUID.class), row.getString(3)), hash(token)).stream().findFirst();
    }

    public List<Session> sessions(UUID owner) {
        return jdbc.query("""
                SELECT id, device_name, created_at, expires_at FROM auth_session
                WHERE owner_id = ? AND revoked_at IS NULL AND expires_at > now()
                ORDER BY created_at DESC, id DESC LIMIT 100
                """, (row, index) -> new Session(row.getObject(1, UUID.class), row.getString(2),
                row.getTimestamp(3).toInstant(), row.getTimestamp(4).toInstant()), owner);
    }

    @Transactional
    public void revoke(UUID owner, UUID session, String action) {
        if (jdbc.update("UPDATE auth_session SET revoked_at = now() WHERE id = ? AND owner_id = ? AND revoked_at IS NULL",
                session, owner) == 1) {
            jdbc.update("DELETE FROM notification_device WHERE session_id = ?", session);
            audit.record(owner, session, action);
        }
    }

    @Transactional
    public void updateDisplayName(UUID owner, String displayName) {
        String clean = displayName.strip();
        if (clean.length() < 2 || clean.length() > 80) {
            throw ApiException.invalid("INVALID_DISPLAY_NAME");
        }
        jdbc.update("UPDATE customer_account SET display_name = ? WHERE id = ?", clean, owner);
        audit.record(owner, owner, "PROFILE_UPDATED");
    }

    @Transactional
    public void requestRecovery(String email) {
        if (config.mailFrom().isBlank() || config.dataKey().isBlank()) {
            throw ApiException.unavailable("RECOVERY_UNAVAILABLE");
        }
        var users = jdbc.queryForList("SELECT id FROM customer_account WHERE email = ? FOR UPDATE", UUID.class, email);
        if (users.isEmpty()) {
            return;
        }
        enqueueEmailAction(users.getFirst(), email, "RESET");
    }

    @Transactional
    public void requestEmailVerification(UUID owner, String proposed) {
        if (config.mailFrom().isBlank() || config.dataKey().isBlank()) {
            throw ApiException.unavailable("EMAIL_VERIFICATION_UNAVAILABLE");
        }
        var emails = jdbc.queryForList("""
                SELECT email FROM customer_account WHERE id = ? AND email_verified_at IS NULL FOR UPDATE
                """, String.class, owner);
        if (!emails.isEmpty()) {
            String address = emails.getFirst() != null ? emails.getFirst() : proposed;
            if (address == null) throw ApiException.invalid("EMAIL_REQUIRED");
            jdbc.update("DELETE FROM recovery_token WHERE owner_id = ? AND purpose = 'VERIFY'", owner);
            enqueueEmailAction(owner, address, "VERIFY");
        }
    }

    @Transactional
    public void confirmEmail(UUID owner, String token) {
        lockAccount(owner);
        var targets = jdbc.queryForList("""
                DELETE FROM recovery_token WHERE hash = ? AND owner_id = ? AND purpose = 'VERIFY' AND expires_at > now()
                RETURNING target_email
                """, String.class, hash(token), owner);
        if (targets.isEmpty()) throw ApiException.invalid("INVALID_VERIFICATION_TOKEN");
        try {
            jdbc.update("""
                    UPDATE customer_account SET email = coalesce(email, ?), email_verified_at = coalesce(email_verified_at, now())
                    WHERE id = ?
                    """, targets.getFirst(), owner);
        } catch (org.springframework.dao.DuplicateKeyException taken) {
            throw ApiException.conflict("EMAIL_ALREADY_IN_USE");
        }
        jdbc.update("DELETE FROM recovery_token WHERE owner_id = ? AND purpose = 'VERIFY'", owner);
        audit.record(owner, owner, "EMAIL_VERIFIED");
    }

    private void enqueueEmailAction(UUID owner, String email, String purpose) {
        UUID message = UUID.randomUUID();
        String token = Crypto.token();
        Timestamp expires = Timestamp.from(clock.instant().plusSeconds(900));
        jdbc.update("INSERT INTO recovery_token (hash, owner_id, purpose, expires_at, target_email) VALUES (?, ?, ?, ?, ?)",
                hash(token), owner, purpose, expires, "VERIFY".equals(purpose) ? email : null);
        byte[] payload = mapper.writeValueAsBytes(Map.of("recipient", email, "token", token, "purpose", purpose));
        jdbc.update("INSERT INTO recovery_mail (id, encrypted_message, expires_at) VALUES (?, ?, ?)",
                message, encryption.encrypt("recovery:" + message, payload), expires);
    }

    private void lockAccount(UUID owner) {
        jdbc.queryForObject("SELECT id FROM customer_account WHERE id = ? FOR UPDATE", UUID.class, owner);
    }

    @Transactional
    public void resetPassword(String token, String password) {
        String hash = hash(token);
        var owners = jdbc.queryForList("""
                SELECT a.id FROM recovery_token t JOIN customer_account a ON a.id = t.owner_id
                WHERE t.hash = ? AND t.purpose = 'RESET' AND t.expires_at > now() FOR UPDATE OF a
                """, UUID.class, hash);
        if (owners.isEmpty() || jdbc.update("DELETE FROM recovery_token WHERE hash = ? AND expires_at > now()", hash) != 1) {
            throw ApiException.invalid("INVALID_RECOVERY_TOKEN");
        }
        UUID owner = owners.getFirst();
        jdbc.update("DELETE FROM recovery_token WHERE owner_id = ? AND purpose = 'RESET'", owner);
        jdbc.update("UPDATE customer_account SET password_hash = ?, email_verified_at = coalesce(email_verified_at, now()) WHERE id = ?", encoder.encode(password), owner);
        jdbc.update("UPDATE auth_session SET revoked_at = now() WHERE owner_id = ? AND revoked_at IS NULL", owner);
        jdbc.update("DELETE FROM notification_device d USING auth_session s WHERE s.id = d.session_id AND s.owner_id = ?", owner);
        audit.record(owner, owner, "PASSWORD_RESET");
    }

    private Tokens issue(UUID owner, UUID session, Instant expires) {
        String access = Crypto.token();
        String refresh = Crypto.token();
        Instant accessExpiry = clock.instant().plus(ACCESS_LIFETIME);
        if (accessExpiry.isAfter(expires)) {
            accessExpiry = expires;
        }
        jdbc.update("""
                INSERT INTO auth_token (hash, session_id, kind, expires_at) VALUES (?, ?, 'ACCESS', ?), (?, ?, 'REFRESH', ?)
                """, hash(access), session, Timestamp.from(accessExpiry), hash(refresh), session, Timestamp.from(expires));
        return new Tokens(access, refresh, accessExpiry, expires, session, owner);
    }

    private String hash(String token) {
        return Crypto.sha256(Crypto.utf8(token));
    }

    public record Tokens(String accessToken, String refreshToken, Instant accessExpiresAt, Instant refreshExpiresAt,
                         UUID sessionId, UUID ownerId) {}
    public record Session(UUID id, String deviceName, Instant createdAt, Instant expiresAt) {}
    private record Account(UUID id, String passwordHash) {}
    private record Refresh(UUID id, UUID owner, Instant expires, boolean used) {}
}
