package com.worknai.mobilepay.modules.admin.application;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal.Role;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("local & !staging & !prod")
@ConditionalOnProperty(prefix = "mobilepay.admin.local-password", name = "enabled", havingValue = "true")
class LocalStaffSeed implements ApplicationRunner {
    private static final int MAX_SEED_BYTES = 8192;
    private final String seedFile;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Validator validator;
    private final PasswordEncoder passwords;
    private final AuditLog audit;

    LocalStaffSeed(@Value("${mobilepay.admin.local-password.seed-file:}") String seedFile, JdbcTemplate jdbc,
                   ObjectMapper mapper, Validator validator, PasswordEncoder passwords, AuditLog audit) {
        this.seedFile = seedFile;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.validator = validator;
        this.passwords = passwords;
        this.audit = audit;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (seedFile.isBlank()) {
            return;
        }
        var entries = readSeed();
        var emails = new HashSet<String>();
        for (var entry : entries) {
            if (entry == null || !validator.validate(entry).isEmpty() || !emails.add(Inputs.email(entry.email()))) {
                throw new IllegalStateException("Invalid or duplicate entry in local staff credential seed");
            }
            seed(Inputs.email(entry.email()), entry.password(), entry.role());
        }
    }

    private SeedAccount[] readSeed() {
        try (var stream = Files.newInputStream(Path.of(seedFile))) {
            byte[] bytes = stream.readNBytes(MAX_SEED_BYTES + 1);
            if (bytes.length > MAX_SEED_BYTES) {
                throw new IllegalStateException("Local staff credential seed exceeds the size limit");
            }
            var entries = mapper.readValue(bytes, SeedAccount[].class);
            if (entries == null || entries.length == 0 || entries.length > 10) {
                throw new IllegalStateException("Local staff credential seed must contain one to ten entries");
            }
            return entries;
        } catch (IOException | JacksonException ignored) {
            throw new IllegalStateException("Could not read local staff credential seed");
        }
    }

    private void seed(String email, String password, Role role) {
        // Concurrent starts use the same identity and existing credentials survive restarts.
        var inserted = jdbc.query("""
                INSERT INTO admin_staff (issuer, subject, role) VALUES (?, ?, ?)
                ON CONFLICT (issuer, subject) DO NOTHING RETURNING id
                """, (row, index) -> row.getObject("id", UUID.class), LocalStaffPasswords.ISSUER, email, role.name());
        UUID id = inserted.isEmpty() ? jdbc.queryForObject("""
                SELECT id FROM admin_staff WHERE issuer = ? AND subject = ?
                """, UUID.class, LocalStaffPasswords.ISSUER, email) : inserted.getFirst();
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM admin_local_credential WHERE staff_id = ?)",
                Boolean.class, id))) {
            return;
        }
        if (jdbc.update("""
                INSERT INTO admin_local_credential (staff_id, email, password_hash) VALUES (?, ?, ?)
                ON CONFLICT (staff_id) DO NOTHING
                """, id, email, passwords.encode(password)) == 1) {
            audit.recordStaff(id, id, "LOCAL_STAFF_CREDENTIAL_SEEDED");
        }
    }

    record SeedAccount(@NotBlank @Email @Size(max = 254) String email,
                       @NotBlank @Size(min = 16, max = 128) String password, @NotNull Role role) {}
}
