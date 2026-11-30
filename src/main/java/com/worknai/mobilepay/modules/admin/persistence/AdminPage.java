package com.worknai.mobilepay.modules.admin.persistence;

import com.worknai.mobilepay.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

public record AdminPage<T>(List<T> items, String nextCursor) {
    public interface Entry {
        UUID id();
        Instant createdAt();
    }

    static <T extends Entry> AdminPage<T> fetch(NamedParameterJdbcTemplate jdbc, String sql, String alias,
                                                MapSqlParameterSource params, RowMapper<T> mapper,
                                                String cursor, int limit) {
        if (cursor != null) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", -1);
                if (parts.length != 2) {
                    throw ApiException.invalid("INVALID_CURSOR");
                }
                Instant created = Instant.parse(parts[0]);
                if (created.isBefore(Instant.EPOCH) || !created.isBefore(Instant.parse("9999-01-01T00:00:00Z"))) {
                    throw ApiException.invalid("INVALID_CURSOR");
                }
                params.addValue("cursorAt", Timestamp.from(created)).addValue("cursorId", UUID.fromString(parts[1]));
            } catch (IllegalArgumentException | DateTimeException ignored) {
                throw ApiException.invalid("INVALID_CURSOR");
            }
            sql += " AND (%1$s.created_at, %1$s.id) < (:cursorAt, :cursorId)".formatted(alias);
        }
        sql += " ORDER BY %1$s.created_at DESC, %1$s.id DESC LIMIT :pageSize".formatted(alias);
        var rows = jdbc.query(sql, params.addValue("pageSize", limit + 1), mapper);
        if (rows.size() <= limit) {
            return new AdminPage<>(List.copyOf(rows), null);
        }
        T last = rows.get(limit - 1);
        String next = Base64.getUrlEncoder().withoutPadding().encodeToString(
                (last.createdAt() + "|" + last.id()).getBytes(StandardCharsets.UTF_8));
        return new AdminPage<>(List.copyOf(rows.subList(0, limit)), next);
    }
}
