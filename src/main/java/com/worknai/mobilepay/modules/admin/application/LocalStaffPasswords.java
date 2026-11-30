package com.worknai.mobilepay.modules.admin.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal.Role;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("local & !staging & !prod")
@ConditionalOnProperty(prefix = "mobilepay.admin.local-password", name = "enabled", havingValue = "true")
public class LocalStaffPasswords {
    static final String ISSUER = "urn:mobilepay:local-password";
    private static final String TOKEN_PREFIX = "mp_staff_";
    private static final Pattern ACCESS_TOKEN = Pattern.compile(TOKEN_PREFIX + "[A-Za-z0-9_-]{43}");
    private static final Duration ACCESS_LIFETIME = Duration.ofMinutes(10);

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final Clock clock;
    private final AuditLog audit;
    private final String dummyHash;

    LocalStaffPasswords(JdbcTemplate jdbc, PasswordEncoder passwords, Clock clock, AuditLog audit) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.clock = clock;
        this.audit = audit;
        this.dummyHash = passwords.encode(Crypto.token());
    }

    @Transactional
    public Access login(String email, String password) {
        var credential = jdbc.query("""
                SELECT c.staff_id, c.password_hash, s.role, s.enabled, s.revision
                FROM admin_local_credential c JOIN admin_staff s ON s.id = c.staff_id
                WHERE c.email = ? AND s.issuer = ? FOR UPDATE OF c
                """, (row, index) -> new Credential(row.getObject("staff_id", UUID.class),
                row.getString("password_hash"), Role.valueOf(row.getString("role")),
                row.getBoolean("enabled"), row.getLong("revision")), email, ISSUER).stream().findFirst().orElse(null);
        boolean correct = passwords.matches(password, credential == null ? dummyHash : credential.passwordHash());
        if (!correct || credential == null || !credential.enabled()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
        }
        String token = TOKEN_PREFIX + Crypto.token();
        Instant expires = clock.instant().plus(ACCESS_LIFETIME);
        jdbc.update("""
                UPDATE admin_local_credential
                SET access_token_hash = ?, access_expires_at = ?, access_staff_revision = ? WHERE staff_id = ?
                """, hash(token), Timestamp.from(expires), credential.revision(), credential.staffId());
        audit.recordStaff(credential.staffId(), credential.staffId(), "LOCAL_STAFF_SESSION_STARTED");
        return new Access(token, expires, credential.role());
    }

    public static boolean isAccessToken(String token) {
        return ACCESS_TOKEN.matcher(token).matches();
    }

    public Optional<StaffPrincipal> authenticate(String token) {
        return jdbc.query("""
                SELECT s.id, s.role FROM admin_local_credential c JOIN admin_staff s ON s.id = c.staff_id
                WHERE c.access_token_hash = ? AND c.access_expires_at > now()
                  AND s.issuer = ? AND s.enabled AND s.revision = c.access_staff_revision
                """, (row, index) -> new StaffPrincipal(row.getObject("id", UUID.class),
                Role.valueOf(row.getString("role"))), hash(token), ISSUER).stream().findFirst();
    }

    @Transactional
    public void logout(UUID staffId, String token) {
        if (jdbc.update("""
                UPDATE admin_local_credential
                SET access_token_hash = NULL, access_expires_at = NULL, access_staff_revision = NULL
                WHERE staff_id = ? AND access_token_hash = ?
                """, staffId, hash(token)) == 1) {
            audit.recordStaff(staffId, staffId, "LOCAL_STAFF_SESSION_ENDED");
        }
    }

    private static String hash(String token) {
        return Crypto.sha256(Crypto.utf8(token));
    }

    private record Credential(UUID staffId, String passwordHash, Role role, boolean enabled, long revision) {}

    public record Access(String accessToken, Instant expiresAt, Role role) {}
}
