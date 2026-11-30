package com.worknai.mobilepay.security;

import com.worknai.mobilepay.config.AdminProperties;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal.Role;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
final class StaffAuthentication {
    private static final Duration MAX_LIFETIME = Duration.ofMinutes(15);
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    private final JdbcTemplate jdbc;
    private final AdminProperties config;
    private final JwtDecoder decoder;

    StaffAuthentication(JdbcTemplate jdbc, AdminProperties config, Environment environment, Clock clock) {
        this.jdbc = jdbc;
        this.config = config;
        decoder = config.enabled() ? buildDecoder(config, environment, clock) : null;
    }

    Optional<StaffPrincipal> authenticate(String token) {
        if (decoder == null || token.length() > 8192 || token.indexOf('.') < 0) {
            return Optional.empty();
        }
        Jwt jwt;
        try {
            jwt = decoder.decode(token);
        } catch (JwtException | IllegalArgumentException ignored) {
            return Optional.empty();
        }
        return jdbc.query("""
                SELECT id, role FROM admin_staff WHERE issuer = ? AND subject = ? AND enabled
                """, (row, index) -> new StaffPrincipal(row.getObject("id", UUID.class),
                Role.valueOf(row.getString("role"))), config.issuer(), jwt.getSubject()).stream().findFirst();
    }

    private static JwtDecoder buildDecoder(AdminProperties config, Environment environment, Clock clock) {
        boolean local = environment.matchesProfiles("local & !prod & !staging");
        validateUri(config.issuer(), local, "MOBILEPAY_ADMIN_ISSUER");
        URI jwks = validateUri(config.jwkSetUri(), local, "MOBILEPAY_ADMIN_JWK_SET_URI");
        if (config.audience().isBlank() || config.requiredAcr().isBlank()) {
            throw new IllegalStateException("Staff authentication requires an explicit audience and MFA acr");
        }
        var retriever = new DefaultResourceRetriever(2_000, 3_000, 128 * 1024) {
            @Override
            protected HttpURLConnection openConnection(URL url) throws IOException {
                var connection = super.openConnection(url);
                connection.setInstanceFollowRedirects(false);
                return connection;
            }
        };
        var source = JWKSourceBuilder.<SecurityContext>create(toUrl(jwks), retriever)
                .cache(Duration.ofMinutes(5).toMillis(), Duration.ofSeconds(4).toMillis())
                .refreshAheadCache(false)
                .rateLimited(Duration.ofSeconds(5).toMillis())
                .build();
        var jwtDecoder = NimbusJwtDecoder.withJwkSource(source).jwsAlgorithm(SignatureAlgorithm.RS256).build();
        var timestamps = new JwtTimestampValidator(CLOCK_SKEW);
        timestamps.setClock(clock);
        timestamps.setAllowEmptyExpiryClaim(false);
        jwtDecoder.setJwtValidator(JwtValidators.createDefaultWithValidators(
                new JwtTypeValidator("at+jwt"), new JwtIssuerValidator(config.issuer()), timestamps,
                jwt -> validateClaims(jwt, config, clock.instant())));
        return jwtDecoder;
    }

    private static OAuth2TokenValidatorResult validateClaims(Jwt jwt, AdminProperties config, Instant now) {
        Instant issued = jwt.getIssuedAt();
        Instant expires = jwt.getExpiresAt();
        List<String> audience = jwt.getAudience();
        String subject = jwt.getSubject();
        if (audience != null && audience.contains(config.audience())
                && config.requiredAcr().equals(jwt.getClaims().get("acr"))
                && subject != null && !subject.isBlank() && subject.length() <= 255
                && subject.codePoints().noneMatch(Character::isISOControl)
                && issued != null && expires != null && expires.isAfter(issued)
                && !issued.isAfter(now.plus(CLOCK_SKEW)) && now.isBefore(expires)
                && !issued.isBefore(expires.minus(MAX_LIFETIME))) {
            return OAuth2TokenValidatorResult.success();
        }
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
    }

    private static URI validateUri(String value, boolean local, String setting) {
        URI uri = URI.create(value);
        boolean loopback = List.of("localhost", "127.0.0.1", "[::1]").contains(
                uri.getHost() == null ? "" : uri.getHost());
        if (value.length() > 512 || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getFragment() != null || uri.getQuery() != null
                || !("https".equals(uri.getScheme()) || local && loopback && "http".equals(uri.getScheme()))) {
            throw new IllegalStateException("Invalid " + setting);
        }
        return uri;
    }

    private static URL toUrl(URI uri) {
        try {
            return uri.toURL();
        } catch (java.net.MalformedURLException exception) {
            throw new IllegalStateException("Invalid MOBILEPAY_ADMIN_JWK_SET_URI", exception);
        }
    }
}
