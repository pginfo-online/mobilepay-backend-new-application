package com.worknai.mobilepay.modules.admin.persistence;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal.Role;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class AdminDirectory {
    private static final String STAFF_COLUMNS = "id, issuer, subject, role, enabled, revision, created_at, updated_at";
    private static final String CUSTOMER_QUERY = """
            SELECT a.id, coalesce(left(a.email, 1) || '***', '—') AS email_hint, a.display_name,
                a.email_verified_at IS NOT NULL AS verified, a.orders_restricted, a.order_restriction_revision, a.created_at
            FROM customer_account a WHERE true
            """;
    private static final RowMapper<Staff> STAFF = (row, index) -> new Staff(row.getObject("id", UUID.class),
            row.getString("issuer"), row.getString("subject"), Role.valueOf(row.getString("role")),
            row.getBoolean("enabled"), row.getLong("revision"), row.getTimestamp("created_at").toInstant(),
            row.getTimestamp("updated_at").toInstant());
    private static final RowMapper<Customer> CUSTOMER = (row, index) -> new Customer(row.getObject("id", UUID.class),
            row.getString("email_hint"), row.getString("display_name"), row.getBoolean("verified"),
            row.getBoolean("orders_restricted"), row.getLong("order_restriction_revision"),
            row.getTimestamp("created_at").toInstant());

    private final NamedParameterJdbcTemplate jdbc;

    AdminDirectory(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, timeout = 5)
    public AdminPage<Staff> staff(String issuer, String cursor, int limit) {
        return AdminPage.fetch(jdbc, "SELECT " + STAFF_COLUMNS + " FROM admin_staff s WHERE issuer = :issuer", "s",
                new MapSqlParameterSource("issuer", issuer), STAFF, cursor, limit);
    }

    public String staffIssuer(UUID actor) {
        return jdbc.queryForObject("SELECT issuer FROM admin_staff WHERE id = :id",
                new MapSqlParameterSource("id", actor), String.class);
    }

    public Staff addStaff(String issuer, String subject, Role role) {
        return jdbc.query("""
                INSERT INTO admin_staff (issuer, subject, role) VALUES (:issuer, :subject, :role)
                ON CONFLICT (issuer, subject) DO NOTHING RETURNING
                """ + STAFF_COLUMNS, new MapSqlParameterSource("issuer", issuer).addValue("subject", subject)
                .addValue("role", role.name()), STAFF).stream().findFirst()
                .orElseThrow(() -> ApiException.conflict("STAFF_IDENTITY_EXISTS"));
    }

    public Staff lockedStaff(UUID id, String issuer) {
        return jdbc.query("SELECT " + STAFF_COLUMNS + " FROM admin_staff WHERE id = :id AND issuer = :issuer FOR UPDATE",
                new MapSqlParameterSource("id", id).addValue("issuer", issuer), STAFF)
                .stream().findFirst().orElseThrow(ApiException::missing);
    }

    public Staff changeStaff(UUID id, Role role, boolean enabled) {
        return jdbc.queryForObject("""
                UPDATE admin_staff SET role = :role, enabled = :enabled, revision = revision + 1, updated_at = now()
                WHERE id = :id RETURNING
                """ + STAFF_COLUMNS, new MapSqlParameterSource("id", id).addValue("role", role.name())
                .addValue("enabled", enabled), STAFF);
    }

    @Transactional(readOnly = true, timeout = 5)
    public AdminPage<Customer> customers(String cursor, int limit) {
        return AdminPage.fetch(jdbc, CUSTOMER_QUERY, "a", new MapSqlParameterSource(), CUSTOMER, cursor, limit);
    }

    public Customer byEmail(String email) {
        return jdbc.query(CUSTOMER_QUERY + " AND a.email = :email", new MapSqlParameterSource("email", email), CUSTOMER)
                .stream().findFirst().orElseThrow(ApiException::missing);
    }

    public Customer customer(UUID id) {
        return customer(id, "");
    }

    public Customer lockedCustomer(UUID id) {
        return customer(id, " FOR UPDATE");
    }

    private Customer customer(UUID id, String lock) {
        return jdbc.query(CUSTOMER_QUERY + " AND a.id = :id" + lock, new MapSqlParameterSource("id", id), CUSTOMER)
                .stream().findFirst().orElseThrow(ApiException::missing);
    }

    public void restrictCustomer(UUID id, boolean restricted) {
        jdbc.update("""
                UPDATE customer_account
                SET orders_restricted = :restricted, order_restriction_revision = order_restriction_revision + 1
                WHERE id = :id
                """, new MapSqlParameterSource("id", id).addValue("restricted", restricted));
    }

    public record Staff(UUID id, String issuer, String subject, Role role, boolean enabled, long revision,
                        Instant createdAt, Instant updatedAt) implements AdminPage.Entry {}
    public record Customer(UUID id, String emailHint, String displayName, boolean emailVerified, boolean ordersRestricted,
                           long restrictionRevision, Instant createdAt) implements AdminPage.Entry {}
}
