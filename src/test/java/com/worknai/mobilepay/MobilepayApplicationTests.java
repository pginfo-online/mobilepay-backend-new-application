package com.worknai.mobilepay;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class MobilepayApplicationTests {
    private static final String PROVIDER_KEY = "test-signing-secret";
    private static final String GATEWAY_WEBHOOK = "test-gateway-webhook";
    private static final String PROVIDER_WEBHOOK = "test-provider-webhook";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static WireMockServer provider;
    private static WireMockServer gateway;
    private static PostgreSQLContainer postgres;
    private static GenericContainer<?> redis;
    private static GenericContainer<?> rabbit;
    private static boolean rabbitEnabled;
    private static WebServerApplicationContext app;
    private static JdbcTemplate db;
    private static String origin;
    private static final String STAFF_AUDIENCE = "mobilepay-integration-admin";
    private static final String STAFF_ACR = "test-mfa";
    private static String staffIssuer;
    private static RSAKey staffKey;
    private static final String LOCAL_ADMIN_EMAIL = "admin-local@example.test";
    private static final String LOCAL_OPERATIONS_EMAIL = "ops-local@example.test";
    private static final String LOCAL_STAFF_PASSWORD = Crypto.token();
    private static Path staffSeed;
    private static Path firebaseFixture;
    private static final String SMS_APP_HASH = "AbCdEfGhIjK";

    @BeforeAll
    static void start() throws Exception {
        String dbUrl = System.getenv("MOBILEPAY_TEST_DB_URL");
        String redisUrl = System.getenv("MOBILEPAY_TEST_REDIS_URL");
        String rabbitUrl = System.getenv("MOBILEPAY_TEST_RABBITMQ_URL");
        String user = System.getenv().getOrDefault("MOBILEPAY_TEST_DB_USER", "mobilepay");
        String password = System.getenv().getOrDefault("MOBILEPAY_TEST_DB_PASSWORD", "");
        if (dbUrl == null || redisUrl == null) {
            org.junit.jupiter.api.Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                    "Start Docker or supply isolated MOBILEPAY_TEST_DB_URL and MOBILEPAY_TEST_REDIS_URL");
            postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));
            redis = new GenericContainer<>(DockerImageName.parse("redis:8-alpine")).withExposedPorts(6379);
            postgres.start();
            redis.start();
            rabbit = new GenericContainer<>(DockerImageName.parse("rabbitmq:4.3-alpine"))
                    .withEnv("RABBITMQ_DEFAULT_USER", "mobilepay")
                    .withEnv("RABBITMQ_DEFAULT_PASS", "localintegration").withExposedPorts(5672);
            rabbit.start();
            rabbitUrl = "amqp://mobilepay:localintegration@" + rabbit.getHost() + ":" + rabbit.getMappedPort(5672);
            dbUrl = postgres.getJdbcUrl();
            user = postgres.getUsername();
            password = postgres.getPassword();
            redisUrl = "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379);
        }
        rabbitEnabled = rabbitUrl != null;
        provider = new WireMockServer(0);
        gateway = new WireMockServer(0);
        provider.start();
        gateway.start();
        staffIssuer = gateway.baseUrl() + "/workforce";
        staffKey = new RSAKeyGenerator(2048).keyID("staff-integration").generate();
        firebaseFixture = Files.createTempFile("mobilepay-firebase-test-", ".json");
        String privateKey = Base64.getMimeEncoder(64, new byte[]{'\n'})
                .encodeToString(staffKey.toRSAPrivateKey().getEncoded());
        Files.writeString(firebaseFixture, JSON.writeValueAsString(Map.of(
                "type", "service_account", "project_id", "mobilepay-test",
                "client_email", "fixture@mobilepay-test.iam.gserviceaccount.com", "client_id", "12345",
                "private_key_id", "fixture", "private_key", "-----BEGIN PRIVATE KEY-----\n" + privateKey + "\n-----END PRIVATE KEY-----\n",
                "token_uri", provider.baseUrl() + "/mock-firebase-token")));
        staffSeed = Files.createTempFile("mobilepay-staff-test-", ".json");
        Files.writeString(staffSeed, JSON.writeValueAsString(List.of(
                Map.of("email", LOCAL_ADMIN_EMAIL, "password", LOCAL_STAFF_PASSWORD, "role", "SECURITY_ADMIN"),
                Map.of("email", LOCAL_OPERATIONS_EMAIL, "password", LOCAL_STAFF_PASSWORD, "role", "OPERATIONS"))));
        app = (WebServerApplicationContext) new SpringApplicationBuilder(MobilepayApplication.class).profiles("local").run(
                "--server.port=0", "--spring.datasource.url=" + dbUrl, "--spring.datasource.username=" + user,
                "--spring.datasource.password=" + password, "--spring.data.redis.url=" + redisUrl,
                "--mobilepay.data-key=" + Base64.getEncoder().encodeToString(new byte[32]), "--mobilepay.money-enabled=true",
                "--mobilepay.rabbit-enabled=" + rabbitEnabled, "--management.health.rabbit.enabled=" + rabbitEnabled,
                "--spring.rabbitmq.addresses=" + (rabbitEnabled ? rabbitUrl : "amqp://guest:guest@127.0.0.1:5672"),
                "--mobilepay.mail-from=integration@example.test",
                "--mobilepay.sms.enabled=true", "--mobilepay.sms.url=" + provider.baseUrl().replace("localhost", "127.0.0.1") + "/sms",
                "--mobilepay.sms.mobile=test", "--mobilepay.sms.password=p+a&ss", "--mobilepay.sms.entity-id=entity",
                "--mobilepay.sms.template-id=template", "--mobilepay.sms.api-key=key", "--mobilepay.sms.sender-id=PGInfo",
                "--mobilepay.sms.default-app-hash=" + SMS_APP_HASH,
                "--mobilepay.sms.otp-key=" + Base64.getEncoder().encodeToString(new byte[32]),
                "--mobilepay.admin.enabled=true", "--mobilepay.admin.issuer=" + staffIssuer,
                "--mobilepay.admin.jwk-set-uri=" + staffIssuer + "/jwks",
                "--mobilepay.admin.audience=" + STAFF_AUDIENCE, "--mobilepay.admin.required-acr=" + STAFF_ACR,
                "--mobilepay.admin.local-password.enabled=true", "--mobilepay.admin.local-password.seed-file=" + staffSeed,
                "--mobilepay.worker.interval=150", "--mobilepay.payonclick.url=" + provider.baseUrl(),
                "--mobilepay.payonclick.key-id=pk_integration_test", "--mobilepay.payonclick.signing-secret=" + PROVIDER_KEY,
                "--mobilepay.payonclick.tpin=4123", "--mobilepay.payonclick.webhook-secret=" + PROVIDER_WEBHOOK,
                "--mobilepay.cashfree.environment=sandbox", "--mobilepay.cashfree.sandbox-loopback=" + gateway.baseUrl().replace("localhost", "127.0.0.1"),
                "--mobilepay.cashfree.key-id=test-client", "--mobilepay.cashfree.key-secret=" + GATEWAY_WEBHOOK,
                "--mobilepay.cashfree.webhook-url=https://example.test/webhooks/cashfree",
                "--mobilepay.whatsapp.enabled=true", "--mobilepay.whatsapp.access-token=test-wa-token",
                "--mobilepay.whatsapp.phone-number-id=1234567890", "--mobilepay.whatsapp.base-url=" + provider.baseUrl(),
                "--mobilepay.whatsapp.gift-base-url=https://mobilepay.cafe",
                "--mobilepay.firebase.enabled=true", "--mobilepay.firebase.project-id=mobilepay-test",
                "--mobilepay.firebase.credentials-path=" + firebaseFixture);
        origin = "http://127.0.0.1:" + app.getWebServer().getPort();
        db = app.getBean(JdbcTemplate.class);
    }

    @AfterAll
    static void stop() throws IOException {
        if (app != null) ((org.springframework.context.ConfigurableApplicationContext) app).close();
        if (provider != null) provider.stop();
        if (gateway != null) gateway.stop();
        if (rabbit != null) rabbit.stop();
        if (redis != null) redis.stop();
        if (postgres != null) postgres.stop();
        if (staffSeed != null) Files.deleteIfExists(staffSeed);
        if (firebaseFixture != null) Files.deleteIfExists(firebaseFixture);
    }

    @BeforeEach
    void clearStubs() {
        provider.resetAll();
        gateway.resetAll();
        gateway.stubFor(get(urlEqualTo("/workforce/jwks")).willReturn(okJson(new JWKSet(staffKey.toPublicJWK()).toString())));
    }

    @Test
    void authenticatesRotatesRevokesAndProtectsAdminEndpoints() throws Exception {
        assertEquals(401, fetch("/api/v1/me", null).status());
        JsonNode tokens = registerAndLogin();
        String access = tokens.path("accessToken").asString();
        assertEquals(200, fetch("/api/v1/me", access).status());
        assertEquals(401, fetch("/api/v1/admin/provider/balance", access).status());
        String customerId = fetch("/api/v1/me", access).json().path("id").asString();
        db.update("UPDATE customer_account SET role='ADMIN' WHERE id=?::uuid", customerId);
        assertEquals(401, fetch("/api/v1/admin/provider/balance", access).status());
        assertEquals(200, fetch("/v3/api-docs", null).status());
        String refreshBody = JSON.writeValueAsString(Map.of("token", tokens.path("refreshToken").asString()));
        var rotated = send("POST", "/api/v1/auth/refresh", null, refreshBody, null);
        assertEquals(200, rotated.status());
        assertEquals(401, fetch("/api/v1/me", access).status());
        assertEquals(401, send("POST", "/api/v1/auth/refresh", null, refreshBody, null).status());
        assertEquals(401, fetch("/api/v1/me", rotated.json().path("accessToken").asString()).status());
        assertEquals(413, send("POST", "/webhooks/cashfree", null, "x".repeat(65537), null).status());
    }

    @Test
    void seededLocalStaffPasswordsHaveSeparateRevocableSessions() throws Exception {
        String base = "/api/v1/admin";
        String login = base + "/auth/login";
        var wrong = send("POST", login, null, staffLogin(LOCAL_ADMIN_EMAIL, "wrong-password"), null);
        var missing = send("POST", login, null, staffLogin("missing-staff@example.test", "wrong-password"), null);
        assertEquals(401, wrong.status());
        assertEquals(401, missing.status());
        assertEquals(wrong.json().path("code").asString(), missing.json().path("code").asString());

        var signedIn = send("POST", login, null,
                staffLogin(LOCAL_ADMIN_EMAIL.toUpperCase(java.util.Locale.ROOT), LOCAL_STAFF_PASSWORD), null);
        assertEquals(200, signedIn.status(), signedIn.body());
        String admin = signedIn.json().path("accessToken").asString();
        assertEquals("SECURITY_ADMIN", fetch(base + "/me", admin).json().path("role").asString());
        assertEquals(401, fetch("/api/v1/me", admin).status());
        assertEquals(403, fetch(base + "/dashboard", admin).status());

        String storedHash = db.queryForObject("SELECT password_hash FROM admin_local_credential WHERE email = ?",
                String.class, LOCAL_ADMIN_EMAIL);
        assertNotEquals(LOCAL_STAFF_PASSWORD, storedHash);
        assertTrue(app.getBean(org.springframework.security.crypto.password.PasswordEncoder.class)
                .matches(LOCAL_STAFF_PASSWORD, storedHash));
        assertEquals(Crypto.sha256(Crypto.utf8(admin)), db.queryForObject(
                "SELECT access_token_hash FROM admin_local_credential WHERE email = ?", String.class, LOCAL_ADMIN_EMAIL));

        String workforceAdmin = provisionStaff("SECURITY_ADMIN");
        UUID workforceId = UUID.fromString(fetch(base + "/me", workforceAdmin).json().path("id").asString());
        assertEquals(2, fetch(base + "/staff", admin).json().path("items").size());
        assertEquals(404, send("PUT", base + "/staff/" + workforceId, admin, """
                {"role":"OPERATIONS","enabled":false,"revision":0,"reasonCode":"LOCAL_REVIEW"}
                """, null).status());

        var first = send("POST", login, null, staffLogin(LOCAL_OPERATIONS_EMAIL, LOCAL_STAFF_PASSWORD), null);
        assertEquals(200, first.status(), first.body());
        String oldToken = first.json().path("accessToken").asString();
        var second = send("POST", login, null, staffLogin(LOCAL_OPERATIONS_EMAIL, LOCAL_STAFF_PASSWORD), null);
        assertEquals(200, second.status(), second.body());
        String current = second.json().path("accessToken").asString();
        assertEquals(401, fetch(base + "/me", oldToken).status());
        assertEquals(200, fetch(base + "/dashboard", current).status());
        assertEquals(403, send("DELETE", base + "/auth/session", workforceAdmin, null, null).status());
        assertEquals(204, send("DELETE", base + "/auth/session", current, null, null).status());
        assertEquals(401, fetch(base + "/me", current).status());
    }

    private static String staffLogin(String email, String password) {
        return JSON.writeValueAsString(Map.of("email", email, "password", password));
    }

    @Test
    void staffAccessRequiresMfaAndDirectoryRoleAndRevokesImmediately() throws Exception {
        String admin = provisionStaff("SECURITY_ADMIN");
        String base = "/api/v1/admin";
        String subject = unique("finance");
        String data = JSON.writeValueAsString(Map.of("subject", subject, "role", "FINANCE", "reasonCode", "TEAM_JOIN"));
        String finance = staffToken(subject, staffIssuer, STAFF_AUDIENCE, STAFF_ACR, "at+jwt", Instant.now());
        assertEquals(401, fetch(base + "/me", finance).status());
        var created = send("POST", base + "/staff", admin, data, null);
        assertEquals(201, created.status(), created.body());
        String id = created.json().path("id").asString();
        assertEquals(409, send("POST", base + "/staff", admin, data, null).status());
        assertEquals(400, send("POST", base + "/staff", admin, data.replace("FINANCE", "SECURITY_ADMIN"), null).status());
        assertEquals("FINANCE", fetch(base + "/me", finance).json().path("role").asString());
        assertEquals(401, fetch(base + "/me",
                staffToken(subject, staffIssuer, STAFF_AUDIENCE, "password", "at+jwt", Instant.now())).status());
        assertEquals(401, fetch(base + "/me",
                staffToken(subject, staffIssuer, "wrong-audience", STAFF_ACR, "at+jwt", Instant.now())).status());
        assertEquals(401, fetch(base + "/me",
                staffToken(subject, staffIssuer + "/wrong", STAFF_AUDIENCE, STAFF_ACR, "at+jwt", Instant.now())).status());
        assertEquals(401, fetch(base + "/me",
                staffToken(subject, staffIssuer, STAFF_AUDIENCE, STAFF_ACR, "JWT", Instant.now())).status());
        assertEquals(401, fetch(base + "/me",
                staffToken(subject, staffIssuer, STAFF_AUDIENCE, STAFF_ACR, "at+jwt", Instant.now().minusSeconds(700))).status());
        assertEquals(403, fetch(base + "/staff", finance).status());
        assertEquals(403, fetch(base + "/dashboard", admin).status());
        assertEquals(401, fetch("/api/v1/me", finance).status());
        assertEquals(200, fetch(base + "/dashboard", finance).status());
        assertEquals(400, fetch(base + "/dashboard?from=2020-01-01", finance).status());
        var page = fetch(base + "/staff?limit=1", admin);
        assertEquals(200, page.status(), page.body());
        assertEquals(1, page.json().path("items").size());
        assertEquals(1, fetch(base + "/staff?limit=1&cursor=" + page.json().path("nextCursor").asString(), admin)
                .json().path("items").size());

        String disable = """
                {"role":"FINANCE","enabled":false,"revision":0,"reasonCode":"TEAM_EXIT"}
                """;
        assertEquals(200, send("PUT", base + "/staff/" + id, admin, disable, null).status());
        assertEquals(401, fetch(base + "/me", finance).status());
        assertEquals(409, send("PUT", base + "/staff/" + id, admin, disable, null).status());
        var audit = fetch(base + "/audit?subjectId=" + id + "&action=STAFF_DISABLED", admin);
        assertEquals(200, audit.status(), audit.body());
        var entry = audit.json().path("items").get(0);
        assertEquals("TEAM_EXIT", entry.path("reasonCode").asString());
        assertEquals(fetch(base + "/me", admin).json().path("id").asString(), entry.path("staffActorId").asString());
    }

    @Test
    void operationsCanRestrictOrdersWithoutLockingCustomersOutOfTheirAccounts() throws Exception {
        String operations = provisionStaff("OPERATIONS");
        String support = provisionStaff("SUPPORT");
        String customer = registerAndLogin().path("accessToken").asString();
        String id = fetch("/api/v1/me", customer).json().path("id").asString();
        String customerPath = "/api/v1/admin/customers/" + id;
        String email = db.queryForObject("SELECT email FROM customer_account WHERE id=?::uuid", String.class, id);
        var lookup = send("POST", "/api/v1/admin/customers/search", support,
                JSON.writeValueAsString(Map.of("email", email)), null);
        assertEquals(200, lookup.status(), lookup.body());
        assertEquals(id, lookup.json().path("id").asString());
        assertFalse(lookup.body().contains(email));
        String restricted = """
                {"restricted":true,"revision":0,"reasonCode":"RISK_REVIEW"}
                """;
        assertEquals(403, send("PUT", customerPath + "/order-restriction", support, restricted, null).status());
        var update = send("PUT", customerPath + "/order-restriction", operations, restricted, null);
        assertEquals(200, update.status(), update.body());
        assertTrue(update.json().path("ordersRestricted").asBoolean());
        assertEquals(200, fetch("/api/v1/me", customer).status());
        assertEquals(200, fetch("/api/v1/transactions", customer).status());
        var rejected = send("POST", "/api/v1/recharge/payments", customer,
                "{\"operatorId\":2,\"number\":\"9876543210\",\"amountMinor\":19900}", unique("restricted"));
        assertEquals(403, rejected.status(), rejected.body());
        assertEquals("ACCOUNT_ORDERS_RESTRICTED", rejected.json().path("code").asString());
        assertEquals(409, send("PUT", customerPath + "/order-restriction", operations, restricted, null).status());
        String restored = restricted.replace("true", "false").replace("0", "1");
        assertFalse(send("PUT", customerPath + "/order-restriction", operations, restored, null)
                .json().path("ordersRestricted").asBoolean());
    }

    @Test
    void otpRegistersOnceCanSignBackInAndPreservesEmailVerificationPolicy() throws Exception {
        String phone = "9888100001";
        var challenge = delivered(phone, null);
        var throttled = send("POST", "/api/v1/auth/otp/request", null, JSON.writeValueAsString(Map.of("phone", "+91" + phone)), null);
        assertEquals(429, throttled.status());
        assertEquals(1, provider.findAll(getRequestedFor(urlPathEqualTo("/sms"))).size());
        var first = sendAsync("POST", "/api/v1/auth/otp/verify", null, challenge, null);
        var second = sendAsync("POST", "/api/v1/auth/otp/verify", null, challenge, null);
        var results = List.of(first.get(), second.get());
        assertEquals(List.of(200, 400), results.stream().map(Reply::status).sorted().toList());
        var tokens = results.stream().filter(r -> r.status() == 200).findFirst().orElseThrow().json();
        String access = tokens.path("accessToken").asString();
        var profile = fetch("/api/v1/me", access).json();
        assertEquals("+91" + phone, profile.path("phone").asString());
        assertTrue(profile.path("email").isNull());
        assertFalse(profile.path("emailVerified").asBoolean());
        assertEquals(profile.path("id").asString(), tokens.path("ownerId").asString());
        allowResend(phone);
        var login = send("POST", "/api/v1/auth/otp/verify", null, delivered(phone, null), null);
        assertEquals(200, login.status());
        assertEquals(profile.path("id").asString(), login.json().path("ownerId").asString());
        var email = unique("phone") + "@example.test";
        assertEquals(202, send("POST", "/api/v1/auth/email-verification", access,
                JSON.writeValueAsString(Map.of("email", email)), null).status());
        assertTrue(fetch("/api/v1/me", access).json().path("email").isNull());
        var job = db.queryForMap("SELECT id, encrypted_message FROM recovery_mail ORDER BY run_at DESC LIMIT 1");
        var mail = JSON.readTree(app.getBean(PayloadEncryption.class).decrypt("recovery:" + job.get("id"), (byte[]) job.get("encrypted_message")));
        assertEquals(email, mail.path("recipient").asString());
        assertEquals(204, send("POST", "/api/v1/auth/email-verification/confirm", access,
                JSON.writeValueAsString(Map.of("token", mail.path("token").asString())), null).status());
        assertTrue(fetch("/api/v1/me", access).json().path("emailVerified").asBoolean());
    }

    @Test
    void otpResendExpiryFailureAndAttemptExhaustion() throws Exception {
        String phone = "9888100002";
        var old = delivered(phone, null);
        allowResend(phone);
        var fresh = delivered(phone, null);
        assertEquals(400, send("POST", "/api/v1/auth/otp/verify", null, old, null).status());
        var id = JSON.readTree(fresh).path("challengeId").asString();
        String wrong = "000000".equals(JSON.readTree(fresh).path("code").asString()) ? "000001" : "000000";
        for (int i = 0; i < 3; i++) {
            assertEquals(400, send("POST", "/api/v1/auth/otp/verify", null, JSON.writeValueAsString(Map.of(
                    "challengeId", id, "code", wrong, "deviceName", "Test")), null).status());
        }
        assertEquals(400, send("POST", "/api/v1/auth/otp/verify", null, fresh, null).status());
        allowResend(phone);
        var expired = delivered(phone, null);
        db.update("UPDATE phone_challenge SET expires_at=now() WHERE phone=?", "+91" + phone);
        assertEquals(400, send("POST", "/api/v1/auth/otp/verify", null, expired, null).status());
        for (String bad : List.of("", "OK", "{\"status\":\"999\"}")) {
            provider.stubFor(get(urlPathEqualTo("/sms")).willReturn(ok(bad)));
            var failed = send("POST", "/api/v1/auth/otp/request", null,
                    JSON.writeValueAsString(Map.of("phone", "98882" + String.format("%05d", bad.length()))), null);
            assertEquals(502, failed.status(), failed.body());
            assertEquals("SMS_DELIVERY_FAILED", failed.json().path("code").asString());
        }
    }

    @Test
    void linksExistingAccountOnlyFromItsVerifiedSession() throws Exception {
        String phone = "9888100003";
        var account = registerAndLogin();
        String access = account.path("accessToken").asString();
        String owner = account.path("ownerId").asString();
        assertEquals(409, send("POST", "/api/v1/auth/phone/request", access,
                JSON.writeValueAsString(Map.of("phone", phone)), null).status());
        db.update("UPDATE customer_account SET email_verified_at=now() WHERE id=?::uuid", owner);
        var body = delivered(phone, access);
        assertEquals(400, send("POST", "/api/v1/auth/otp/verify", null, body, null).status());
        assertEquals(401, send("POST", "/api/v1/auth/phone/verify", null, body, null).status());
        assertEquals(400, send("POST", "/api/v1/auth/phone/verify", registerAndLogin().path("accessToken").asString(), body, null).status());
        assertEquals(204, send("POST", "/api/v1/auth/phone/verify", access, body, null).status());
        allowResend(phone);
        var login = send("POST", "/api/v1/auth/otp/verify", null, delivered(phone, null), null);
        assertEquals(200, login.status());
        assertEquals(owner, login.json().path("ownerId").asString());
    }

    private static void allowResend(String phone) {
        app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class)
                .delete("mobilepay:rate:otp-resend:" + Crypto.sha256(Crypto.utf8("+91" + phone)));
    }

    private static String delivered(String phone, String access) throws Exception {
        return delivered(phone, access, null);
    }

    @Test
    void otpRetrieverUsesSixDigitsAndTheServerApprovedHash() throws Exception {
        String body = delivered("9888100004", null, "AnotherHash");
        assertEquals(200, send("POST", "/api/v1/auth/otp/verify", null, body, null).status());
        assertEquals(400, send("POST", "/api/v1/auth/otp/verify", null, body, null).status());
    }

    private static String delivered(String phone, String access, String appHash) throws Exception {
        provider.stubFor(get(urlPathEqualTo("/sms")).withQueryParam("mobile", equalTo("test"))
                .withQueryParam("pass", equalTo("p+a&ss")).withQueryParam("restype", equalTo("json"))
                .withQueryParam("apikey", equalTo("key")).withQueryParam("peid", equalTo("entity"))
                .withQueryParam("templateid", equalTo("template")).withQueryParam("senderid", equalTo("PGInfo"))
                .willReturn(okJson("{\"status\":\"000\",\"messageid\":\"accepted\"}")));
        var reply = send("POST", access == null ? "/api/v1/auth/otp/request" : "/api/v1/auth/phone/request", access,
                JSON.writeValueAsString(appHash == null ? Map.of("phone", phone) : Map.of("phone", phone, "appHash", appHash)), null);
        assertEquals(202, reply.status(), reply.body());
        assertEquals(300, reply.json().path("expiresInSeconds").asInt());
        assertEquals(30, reply.json().path("resendAfterSeconds").asInt());
        assertFalse(reply.json().has("code"));
        int length = 6;
        assertEquals(length, reply.json().path("codeLength").asInt());
        var messages = provider.findAll(getRequestedFor(urlPathEqualTo("/sms")).withQueryParam("to", equalTo(phone)));
        var pattern = java.util.regex.Pattern.compile("<#> Dear User, aiBus login verification code is ([0-9]{" + length
                + "})[.] Valid for 5 minutes[.] Do not share[.]\n\n" + SMS_APP_HASH);
        String id = reply.json().path("challengeId").asString();
        String mac = db.queryForObject("SELECT code_mac FROM phone_challenge WHERE challenge_id=?::uuid", String.class, id);
        String code = messages.stream().map(sms -> pattern.matcher(sms.queryParameter("msg").firstValue()))
                .filter(java.util.regex.Matcher::matches).map(matcher -> matcher.group(1)).filter(value -> mac.equals(
                        Crypto.hmac(Base64.getEncoder().encodeToString(new byte[32]), Crypto.utf8("phone-otp:" + id + ":" + value))))
                .findFirst().orElseThrow();
        return JSON.writeValueAsString(Map.of("challengeId", id, "code", code, "deviceName", "Test phone"));
    }

    @Test
    void emailVerificationTokenBelongsToOneCustomerAndIsSingleUse() throws Exception {
        String user = fundedCustomer();
        String foreign = registerAndLogin().path("accessToken").asString();
        assertFalse(fetch("/api/v1/me", user).json().path("emailVerified").asBoolean());
        assertEquals(202, send("POST", "/api/v1/auth/email-verification", user, null, null).status());
        var job = db.queryForMap("SELECT id, encrypted_message FROM recovery_mail ORDER BY run_at DESC LIMIT 1");
        var encryption = app.getBean(PayloadEncryption.class);
        var sealed = JSON.readTree(encryption.decrypt("recovery:" + job.get("id"), (byte[]) job.get("encrypted_message")));
        String body = JSON.writeValueAsString(Map.of("token", sealed.path("token").asString()));
        assertEquals(400, send("POST", "/api/v1/auth/email-verification/confirm", foreign, body, null).status());
        assertEquals(204, send("POST", "/api/v1/auth/email-verification/confirm", user, body, null).status());
        assertTrue(fetch("/api/v1/me", user).json().path("emailVerified").asBoolean());
        assertEquals(400, send("POST", "/api/v1/auth/email-verification/confirm", user, body, null).status());
    }

    @Test
    void mapsAdHocBillAndSignsTheEncodedCatalogueQuery() throws Exception {
        String user = fundedCustomer();
        provider.stubFor(get(urlPathEqualTo("/ext/v1/bbps/billers"))
                .withQueryParam("q", equalTo("Adani & Sons"))
                .willReturn(okJson("""
                        {"success":true,"data":{"billers":[]}}
                        """)));
        var catalogue = fetch("/api/v1/bbps/billers?category=electricity&q=Adani%20%26%20Sons", user);
        assertEquals(200, catalogue.status(), catalogue.body());
        var request = provider.findAll(getRequestedFor(urlPathEqualTo("/ext/v1/bbps/billers"))).getFirst();
        var uri = URI.create(request.getUrl());
        assertEquals("category=electricity&page=1&per_page=50&q=Adani%20%26%20Sons", uri.getRawQuery());
        assertEquals(PayonclickClient.sign(PROVIDER_KEY, "GET", uri.getRawPath(), uri.getRawQuery(),
                request.getHeader("X-Timestamp"), request.getHeader("X-Nonce"), new byte[0]), request.getHeader("X-Signature"));
        provider.stubFor(post(urlEqualTo("/ext/v1/bbps/bill/fetch")).willReturn(okJson("""
                {"success":true,"data":{"bill_token":"adhoc-opaque","fetch_status":"FAILED",
                "biller_id":"TATASKY00NAT01","biller_name":"Tata Play","bill":null,"allow_manual_amount":true,"expires_in":900}}
                """)));
        var fetched = send("POST", "/api/v1/bbps/fetch", user, """
                {"billerId":"TATASKY00NAT01","mobileNumber":"9876543210",
                "customerParams":[{"paramName":"Subscriber Number","paramValue":"1234567890"}]}
                """, null);
        assertEquals(200, fetched.status(), fetched.body());
        assertTrue(fetched.json().path("manualAmount").asBoolean());
        assertFalse(fetched.body().contains("adhoc-opaque"));
    }

    @Test
    void concurrentRechargeProducesOneOrderOneFulfillmentAndBalancedPostings() throws Exception {
        String charge = Long.toString(System.nanoTime());
        String ref = unique("RCG");
        stubCheckout(charge, 19900, 19900);
        stubQuote();
        String user = fundedCustomer();
        String foreign = registerAndLogin().path("accessToken").asString();
        String key = UUID.randomUUID().toString();
        var requests = new ArrayList<CompletableFuture<Reply>>();
        String request = """
                {"operatorId":2,"number":"+919876543210","amountMinor":19900}
                """;
        assertEquals(400, send("POST", "/api/v1/recharge/payments", user,
                request.replace("19900", "19900.5"), key).status());
        for (int i = 0; i < 6; i++) {
            requests.add(sendAsync("POST", "/api/v1/recharge/payments", user, request, key));
        }
        var ids = requests.stream().map(CompletableFuture::join).map(reply -> {
            assertEquals(202, reply.status(), reply.body());
            return reply.json().path("id").asString();
        }).distinct().toList();
        assertEquals(1, ids.size());
        String id = ids.getFirst();
        assertEquals(404, fetch("/api/v1/transactions/" + id, foreign).status());
        assertNull(db.queryForObject("SELECT capture_id FROM payment WHERE id = ?::uuid", String.class, id));
        assertEquals(409, send("POST", "/api/v1/recharge/payments", user,
                request.replace("19900", "29900"), key).status());
        provider.stubFor(post(urlEqualTo("/ext/v1/recharge/recharge"))
                .withRequestBody(matchingJsonPath("$.client_reference", equalTo(id)))
                .willReturn(okJson(rechargeResult(id, ref, "SUCCESS", false))));
        await(() -> status(id).equals("PENDING_PAYMENT"));
        String checkoutPath = "/api/v1/checkout/" + id;
        gateway.stubFor(get(urlEqualTo("/pg/orders/" + id)).inScenario("checkout-session")
                .whenScenarioStateIs("Started").willSetStateTo("Opened")
                .willReturn(okJson(JSON.writeValueAsString(Map.of("order_id", id, "order_amount", 199,
                        "order_currency", "INR", "order_status", "ACTIVE", "payment_session_id", "test-session")))));
        assertEquals(404, fetch(checkoutPath + "/session", foreign).status());
        assertEquals(404, send("POST", checkoutPath + "/confirm", foreign, null, null).status());
        var session = fetch(checkoutPath + "/session", user);
        assertEquals(200, session.status(), session.body());
        assertEquals("test-session", session.json().path("paymentSessionId").asString());
        assertEquals("sandbox", session.json().path("environment").asString());
        assertEquals(202, send("POST", checkoutPath + "/confirm", user, null, null).status());
        gatewayEvent(id, "valid");
        await(() -> status(id).equals("SUCCESS"));
        gateway.verify(1, postRequestedFor(urlEqualTo("/pg/orders"))
                .withRequestBody(matchingJsonPath("$.order_id", equalTo(id))));
        provider.verify(1, postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge")));
        var sent = provider.findAll(postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge"))).getFirst();
        assertEquals(PayonclickClient.sign(PROVIDER_KEY, "POST", "/ext/v1/recharge/recharge", "",
                sent.getHeader("X-Timestamp"), sent.getHeader("X-Nonce"), sent.getBody()), sent.getHeader("X-Signature"));
        assertEquals("4123", JSON.readTree(sent.getBody()).path("tpin").asString());
        assertEquals(6, db.queryForObject("SELECT count(*) FROM ledger_posting WHERE payment_id = ?::uuid", Integer.class, id));
        assertEquals(0L, db.queryForObject("SELECT sum(signed_minor) FROM ledger_posting WHERE payment_id = ?::uuid", Long.class, id));
        assertThrows(org.springframework.dao.DataAccessException.class, () ->
                db.update("UPDATE ledger_journal SET amount_minor=1 WHERE payment_id=?::uuid", id));
        assertThrows(org.springframework.dao.DataAccessException.class, () ->
                db.update("UPDATE payment SET status='PENDING_PAYMENT' WHERE id=?::uuid", id));
        assertEquals(202, send("POST", "/api/v1/recharge/payments", user, request, key).status());
        assertEquals(200, fetch("/api/v1/transactions/" + id + "/receipt", user).status());
        assertEquals(404, fetch("/api/v1/transactions/" + id + "/receipt", foreign).status());
        var inbox = fetch("/api/v1/notifications?limit=1", user).json();
        var update = inbox.path("notifications").get(0);
        assertEquals("SUCCESS", update.path("status").asString());
        assertEquals(id, update.path("transactionId").asString());
        assertEquals(false, update.path("read").asBoolean());
        assertEquals(1, fetch("/api/v1/notifications?limit=1&beforeId=" + inbox.path("nextBeforeId").asLong(),
                user).json().path("notifications").size());
        assertEquals(0, fetch("/api/v1/notifications", foreign).json().path("notifications").size());
        String markRead = "/api/v1/notifications/" + update.path("id").asLong() + "/read";
        assertEquals(404, send("POST", markRead, foreign, null, null).status());
        assertEquals(204, send("POST", markRead, user, null, null).status());
        assertEquals(204, send("POST", markRead, user, null, null).status());
        assertEquals(true, fetch("/api/v1/notifications?limit=1", user).json()
                .path("notifications").get(0).path("read").asBoolean());
        String finance = provisionStaff("FINANCE");
        String auditor = provisionStaff("AUDITOR");
        String reconcile = "/api/v1/admin/reconciliation";
        String payments = "/api/v1/admin/payments";
        var search = fetch(payments + "?reference=" + charge + "&status=SUCCESS", finance);
        assertEquals(200, search.status(), search.body());
        assertEquals(id, search.json().path("items").get(0).path("id").asString());
        var detail = fetch(payments + "/" + id, finance);
        assertEquals(200, detail.status(), detail.body());
        assertEquals("SUCCESS", detail.json().path("payment").path("status").asString());
        assertFalse(detail.body().contains("9876543210"));
        assertFalse(detail.body().contains("encryptedTarget"));
        assertEquals(3, fetch(payments + "/" + id + "/ledger", auditor).json().size());
        assertEquals(3, fetch(reconcile + "/" + id + "/coverage", finance).json().path("missingEvidence").size());
        String bankLine = JSON.writeValueAsString(Map.of("source", "BANK", "status", "SETTLED",
                "paymentId", id, "evidenceId", unique("settled"), "externalReference", charge,
                "amountMinor", 19900, "occurredAt", "2026-01-01T00:00:00Z"));
        assertEquals(403, send("POST", reconcile + "/evidence", auditor, bankLine, null).status());
        assertEquals("AMOUNT_MISMATCH", send("POST", reconcile + "/evidence", finance,
                bankLine.replace("19900", "19800").replace("settled", "mismatch"), null).json().path("match").asString());
        assertEquals(3, fetch(reconcile + "/" + id + "/coverage", finance).json().path("missingEvidence").size());
        var matching = send("POST", reconcile + "/evidence", finance, bankLine, null);
        assertEquals(200, matching.status(), matching.body());
        assertEquals("MATCHED", matching.json().path("match").asString());
        assertEquals("MATCHED", send("POST", reconcile + "/evidence", finance, bankLine, null).json().path("match").asString());
        assertEquals(409, send("POST", reconcile + "/evidence", finance, bankLine.replace("19900", "19800"), null).status());
        assertEquals(2, fetch(reconcile + "/" + id + "/coverage", finance).json().path("missingEvidence").size());
        var evidence = fetch(reconcile + "/evidence?limit=1&paymentId=" + id, auditor);
        assertEquals(200, evidence.status(), evidence.body());
        String nextEvidence = evidence.json().path("nextCursor").asString();
        assertFalse(nextEvidence.isBlank());
        assertEquals(1, fetch(reconcile + "/evidence?limit=1&paymentId=" + id + "&cursor=" + nextEvidence, auditor)
                .json().path("items").size());
        var csv = fetch("/api/v1/admin/reports/ledger.csv", finance);
        assertEquals(200, csv.status(), csv.body());
        assertTrue(csv.body().contains("CAPTURE"));

        String localDispute = "12345678";
        String otherDispute = "98765432";
        signedEvent(disputeJson(localDispute, id, charge), true);
        signedEvent(disputeJson(otherDispute, id, "98765"), true);
        String disputePath = "/api/v1/admin/disputes";
        var cases = fetch(disputePath + "?limit=2", finance);
        assertEquals(200, cases.status(), cases.body());
        assertEquals(1, cases.json().path("items").size());
        assertEquals(id, cases.json().path("items").get(0).path("paymentId").asString());
        assertTrue(cases.json().path("nextSkip").isNull() || cases.json().path("nextSkip").isMissingNode());
        assertFalse(cases.body().contains("private dispute evidence"));
        assertEquals(200, fetch(disputePath + "/" + localDispute, finance).status());
        assertEquals(404, fetch(disputePath + "/" + otherDispute, finance).status());
        assertEquals(403, fetch(disputePath + "?limit=2", auditor).status());
        if (rabbitEnabled) {
            await(() -> db.queryForObject("""
                    SELECT count(*) FROM outbox_event WHERE payment_id=?::uuid AND event_type='SUCCESS' AND published_at IS NOT NULL
                    """, Integer.class, id) == 1);
        }
        assertEquals(1, fetch("/api/v1/transactions?limit=1", user).json().path("transactions").size());
    }

    @Test
    void billFetchTokenIsScopedAndUncertainSubmissionIsRecoveredByOriginalReference() throws Exception {
        String charge = Long.toString(System.nanoTime());
        String ref = unique("BBP");
        stubCheckout(charge, 110250, 110250);
        provider.stubFor(post(urlEqualTo("/ext/v1/bbps/bill/fetch")).willReturn(okJson("""
                {"success":true,"data":{"biller_id":"RELI00000MUM03","biller_name":"Adani Electricity",
                "bill_token":"opaque-provider-token","allow_manual_amount":false,"fetch_status":"SUCCESS",
                "bill":{"bill_amount":1102.50,"minimum_due":""},"expires_in":900}}
                """)));
        String user = fundedCustomer();
        String foreign = registerAndLogin().path("accessToken").asString();
        var fetched = send("POST", "/api/v1/bbps/fetch", user, """
                {"billerId":"RELI00000MUM03","mobileNumber":"9876543210",
                "customerParams":[{"paramName":"Consumer number","paramValue":"123456789"}]}
                """, null);
        assertEquals(200, fetched.status(), fetched.body());
        assertFalse(fetched.body().contains("opaque-provider-token"));
        String orderBody = JSON.writeValueAsString(Map.of(
                "contextId", fetched.json().path("contextId").asString(), "amountMinor", 110250));
        assertEquals(404, send("POST", "/api/v1/bbps/payments", foreign, orderBody, unique("foreign")).status());
        assertEquals(400, send("POST", "/api/v1/bbps/payments", user,
                orderBody.replace("110250", "110251"), unique("amount")).status());
        var created = send("POST", "/api/v1/bbps/payments", user, orderBody, unique("bill"));
        assertEquals(202, created.status(), created.body());
        String id = created.json().path("id").asString();
        assertEquals(409, send("POST", "/api/v1/bbps/payments", user, orderBody, unique("second")).status());
        provider.stubFor(post(urlEqualTo("/ext/v1/bbps/bill/pay")).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));
        provider.stubFor(get(urlEqualTo("/ext/v1/bbps/transaction/by-client-reference/" + id)).willReturn(okJson("""
                {"success":true,"data":{"reference_id":"%s","client_reference":"%s","status":"SUCCESS","amount":1102.50}}
                """.formatted(ref, id))));
        provider.stubFor(get(urlEqualTo("/ext/v1/bbps/transaction/" + ref)).willReturn(okJson("""
                {"success":true,"data":{"reference_id":"%s","client_reference":"%s","status":"SUCCESS","amount":1102.50,
                "biller_id":"RELI00000MUM03","bbps_txn_id":"NETWORK123","refunded":false}}
                """.formatted(ref, id))));
        await(() -> status(id).equals("PENDING_PAYMENT"));
        gatewayEvent(id, "valid");
        await(() -> status(id).equals("UNKNOWN_PROVIDER"));
        assertTrue(db.queryForObject("SELECT run_at > now() + interval '115 seconds' FROM payment_work WHERE payment_id=?::uuid",
                Boolean.class, id));
        advance(id);
        await(() -> ref.equals(db.queryForObject("SELECT provider_reference FROM payment WHERE id=?::uuid", String.class, id)));
        advance(id);
        await(() -> status(id).equals("SUCCESS"));
        provider.verify(1, postRequestedFor(urlEqualTo("/ext/v1/bbps/bill/pay")));

        String delivery = UUID.randomUUID().toString();
        String webhook = """
                {"event":"bill.success","delivery_id":"%s","data":{"client_reference":"%s","reference_id":"%s"}}
                """.formatted(delivery, id, ref);
        Map<String, String> headers = Map.of("X-POC-Event", "bill.success", "X-POC-Delivery-Id", delivery,
                "X-POC-Signature", "sha256=" + Crypto.hmac(PROVIDER_WEBHOOK, Crypto.utf8(webhook)));
        assertEquals(204, submit("POST", "/webhooks/payonclick", webhook, headers).join().status());
        assertEquals(204, submit("POST", "/webhooks/payonclick", webhook, headers).join().status());
        assertEquals(1, db.queryForObject("SELECT count(*) FROM webhook_delivery WHERE source='PAYONCLICK' AND delivery_id=?",
                Integer.class, delivery));

        String providerComplaintId = unique("case");
        provider.stubFor(post(urlEqualTo("/ext/v1/bbps/complaint")).willReturn(okJson("""
                {"success":true,"data":{"complaint_id":"%s","reference_id":"%s"}}
                """.formatted(providerComplaintId, ref))));
        provider.stubFor(get(urlEqualTo("/ext/v1/bbps/complaint/" + providerComplaintId)).willReturn(okJson("""
                {"success":true,"data":{"complaint_id":"%s","complaint_status":"IN_PROGRESS"}}
                """.formatted(providerComplaintId))));
        var raised = send("POST", "/api/v1/bbps/complaints/" + id, user, """
                {"type":"amount_not_adjusted","description":"Customer reported a missing adjustment"}
                """, unique("complaint"));
        assertEquals(202, raised.status(), raised.body());
        assertEquals("REGISTERED", raised.json().path("status").asString());
        String complaintId = raised.json().path("id").asString();
        String support = provisionStaff("SUPPORT");
        String cases = "/api/v1/admin/complaints";
        var listed = fetch(cases + "?paymentId=" + id + "&reviewStatus=OPEN", support);
        assertEquals(200, listed.status(), listed.body());
        assertEquals(complaintId, listed.json().path("items").get(0).path("id").asString());
        assertEquals("IN_PROGRESS", fetch(cases + "/" + complaintId + "/provider-status", support)
                .json().path("providerStatus").asString());
        String review = """
                {"status":"ESCALATED","revision":0,"reasonCode":"PROVIDER_FOLLOWUP"}
                """;
        var updated = send("PUT", cases + "/" + complaintId + "/review", support, review, null);
        assertEquals(200, updated.status(), updated.body());
        assertEquals("ESCALATED", updated.json().path("reviewStatus").asString());
        assertEquals("REGISTERED", updated.json().path("registrationStatus").asString());
        assertEquals(409, send("PUT", cases + "/" + complaintId + "/review", support, review, null).status());
        assertEquals("IN_PROGRESS", fetch("/api/v1/bbps/complaints/" + complaintId, user)
                .json().path("providerStatus").asString());
    }

    @Test
    void confirmedProviderFailureRefundsOnlyTheVerifiedCapture() throws Exception {
        String charge = Long.toString(System.nanoTime());
        stubCheckout(charge, 19900, 19900);
        stubQuote();
        String user = fundedCustomer();
        var created = send("POST", "/api/v1/recharge/payments", user, """
                {"operatorId":2,"number":"9876543210","amountMinor":19900}
                """, unique("refund"));
        assertEquals(202, created.status(), created.body());
        String id = created.json().path("id").asString();
        provider.stubFor(post(urlEqualTo("/ext/v1/recharge/recharge")).willReturn(okJson(
                rechargeResult(id, unique("RCG"), "FAILED", true))));
        stubRefund(id, charge);
        await(() -> status(id).equals("PENDING_PAYMENT"));
        gatewayEvent(id, "valid");
        await(() -> status(id).equals("REFUNDED"));
        gateway.verify(1, postRequestedFor(urlEqualTo("/pg/orders/" + id + "/refunds")));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM ledger_journal WHERE payment_id=?::uuid AND event_type='CUSTOMER_REFUND'
                """, Integer.class, id));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM ledger_journal WHERE payment_id=?::uuid AND event_type='PROVIDER_REVERSAL'
                """, Integer.class, id));
        var refunds = fetch("/api/v1/admin/refunds?reference=" + id, provisionStaff("OPERATIONS"));
        assertEquals(200, refunds.status(), refunds.body());
        assertEquals("REFUNDED", refunds.json().path("items").get(0).path("status").asString());
    }

    @Test
    void dthOrderRecoversAnUncertainCashfreeCreateByOrderId() throws Exception {
        provider.stubFor(get(urlPathEqualTo("/ext/v1/recharge/quote"))
                .withQueryParam("operator_id", equalTo("104"))
                .willReturn(okJson("""
                        {"success":true,"data":{"operator_id":104,"service":"DTH","amount":350,"sufficient":true}}
                        """)));
        gateway.stubFor(post(urlEqualTo("/pg/orders")).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));
        String user = fundedCustomer();
        var created = send("POST", "/api/v1/dth/payments", user, """
                {"operatorId":104,"number":"1234567890","amountMinor":35000}
                """, unique("dth"));
        assertEquals(202, created.status(), created.body());
        String id = created.json().path("id").asString();
        gateway.stubFor(get(urlEqualTo("/pg/orders/" + id)).willReturn(okJson("""
                {"order_id":"%s","order_amount":350,"order_currency":"INR"}
                """.formatted(id))));
        await(() -> "LOOKUP_ORDER".equals(db.queryForObject("""
                SELECT (SELECT stage FROM payment_work WHERE payment_id=?::uuid AND lease_token IS NULL)
                """, String.class, id)));
        advance(id);
        await(() -> status(id).equals("PENDING_PAYMENT"));
        assertEquals(id, fetch("/api/v1/transactions/" + id, user).json().path("checkoutOrderId").asString());
        gateway.verify(1, postRequestedFor(urlEqualTo("/pg/orders"))
                .withRequestBody(matchingJsonPath("$.order_id", equalTo(id))));
        provider.verify(0, postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge")));
    }

    @Test
    void wrongGatewayAmountNeverDispatchesProviderAndForgedWebhookIsRejected() throws Exception {
        stubCheckout(Long.toString(System.nanoTime()), 19900, 19800);
        stubQuote();
        String user = fundedCustomer();
        var created = send("POST", "/api/v1/recharge/payments", user, """
                {"operatorId":2,"number":"9876543210","amountMinor":19900}
                """, unique("mismatch"));
        assertEquals(202, created.status(), created.body());
        String id = created.json().path("id").asString();
        await(() -> status(id).equals("PENDING_PAYMENT"));
        gatewayEvent(id, "forged");
        gatewayEvent(id, "valid");
        await(() -> "REVIEW".equals(db.queryForObject("SELECT stage FROM payment_work WHERE payment_id=?::uuid", String.class, id)));
        String route = "/api/v1/admin/reconciliation/" + id + "/replay-read";
        assertEquals(403, send("POST", route, provisionStaff("FINANCE"), null, null).status());
        String staff = provisionStaff("OPERATIONS");
        assertEquals(202, send("POST", route, staff, null, null).status());
        await(() -> "REVIEW".equals(db.queryForObject("SELECT stage FROM payment_work WHERE payment_id=?::uuid", String.class, id)));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM audit_event WHERE subject_id=?::uuid AND staff_actor_id IS NOT NULL
                    AND action='RECONCILIATION_READ_REPLAYED'
                """, Integer.class, id));
        provider.verify(0, postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge")));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM ledger_journal WHERE payment_id=?::uuid", Integer.class, id));
    }

    @Test
    void lateCashfreeCaptureRefundsGiftWithoutOpeningClaim() throws Exception {
        String capture = "56789012";
        stubCheckout(capture, 19900, 19900);
        stubQuote();
        provider.stubFor(get(urlEqualTo("/ext/v1/recharge/operators?service=PREPAID")).willReturn(okJson("""
                {"success":true,"data":{"operators":[{"operator_id":2,"name":"Jio","service":"PREPAID","is_available":true}]}}
                """)));
        String token = fundedCustomer();
        var gift = send("POST", "/api/v1/gifts", token, """
                {"category":"RECHARGE","recipientName":"Test recipient","recipientPhone":"9888100006",
                 "payload":{"operatorId":2,"amountMinor":19900}}
                """, unique("late-gift"));
        assertEquals(200, gift.status(), gift.body());
        String id = gift.json().path("paymentId").asString();
        String code = gift.json().path("giftCode").asString();
        await(() -> "PENDING_PAYMENT".equals(status(id)));
        db.update("UPDATE payment SET status='EXPIRED' WHERE id=?::uuid", id);
        stubRefund(id, capture);
        String event = """
                {"type":"PAYMENT_SUCCESS_WEBHOOK","data":{"order":{"order_id":"%s"},"payment":{"cf_payment_id":"%s"}}}
                """.formatted(id, capture);
        signedEvent(event, true);
        signedEvent(event.replace("\"data\"", "\"event_time\":\"different delivery\",\"data\""), true);
        await(() -> "REFUND_PENDING".equals(status(id)) || "REFUNDED".equals(status(id)));
        advance(id);
        await(() -> "REFUNDED".equals(status(id)));
        assertEquals("REFUNDED", giftStatus(code, token));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM webhook_delivery WHERE source='CASHFREE' AND delivery_id=?",
                Integer.class, id + ":" + capture));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM gift_event WHERE event_type='GIFT_FUNDED' AND gift_id=?::uuid",
                Integer.class, gift.json().path("id").asString()));
        provider.verify(0, postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge")));
    }

    @Test
    void externalRefundPreventsFulfillment() throws Exception {
        String capture = "34567890";
        stubCheckout(capture, 19900, 19900);
        stubQuote();
        var user = fundedCustomer();
        var created = send("POST", "/api/v1/recharge/payments", user, """
                {"operatorId":2,"number":"9876543210","amountMinor":19900}
                """, unique("external-refund"));
        assertEquals(202, created.status(), created.body());
        var id = created.json().path("id").asString();
        gateway.stubFor(get(urlEqualTo("/pg/orders/" + id + "/refunds")).willReturn(okJson("""
                [{"order_id":"%s","cf_payment_id":"%s","refund_amount":199,"refund_status":"SUCCESS"}]
                """.formatted(id, capture))));
        await(() -> status(id).equals("PENDING_PAYMENT"));
        gatewayEvent(id, "valid");
        gatewayEvent(id, "valid");
        await(() -> "REVIEW".equals(db.queryForObject("SELECT stage FROM payment_work WHERE payment_id=?::uuid", String.class, id)));
        provider.verify(0, postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge")));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM ledger_journal WHERE payment_id=?::uuid", Integer.class, id));
    }

    private static String disputeJson(String dispute, String order, String capture) {
        return """
                {"type":"DISPUTE_CREATED","data":{"dispute":{"dispute_id":"%s","dispute_amount":199,
                "dispute_amount_currency":"INR","dispute_status":"DISPUTE_CREATED","dispute_type":"DISPUTE","reason_code":"1402",
                "created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"},
                "order_details":{"order_id":"%s","cf_payment_id":"%s"}}}
                """.formatted(dispute, order, capture);
    }

    private static void stubQuote() {
        provider.stubFor(get(urlPathEqualTo("/ext/v1/recharge/quote")).withQueryParam("amount", equalTo("199"))
                .withQueryParam("operator_id", equalTo("2")).willReturn(okJson("""
                        {"success":true,"data":{"operator_id":2,"service":"PREPAID","amount":199,
                        "sufficient":true,"wallet_balance":12000.00}}
                        """)));
    }

    @Test
    void giftMeRechargeEndToEndClaimFulfillFailureCancelAndExpiry() throws Exception {
        // 1. Setup sender (email + phone OTP user so sender also receives WhatsApp claimed/failed templates)
        String senderPhone = "9876543211";
        String recipientPhone = "9876543210";
        String senderToken = loginWithPhoneOtp(senderPhone).path("accessToken").asString();
        assertEquals(200, send("PATCH", "/api/v1/me", senderToken,
                JSON.writeValueAsString(Map.of("displayName", "Madhav")), null).status());

        // Stub WhatsApp Meta Graph API + Payonclick catalogue/quote
        provider.stubFor(post(urlEqualTo("/v21.0/1234567890/messages")).willReturn(okJson("""
                {"messaging_product":"whatsapp","messages":[{"id":"wamid.test123"}]}
                """)));
        provider.stubFor(get(urlEqualTo("/ext/v1/recharge/operators?service=PREPAID")).willReturn(okJson("""
                {"success":true,"data":{"operators":[{"operator_id":2,"name":"Jio","service":"PREPAID","is_available":true}]}}
                """)));
        provider.stubFor(get(urlEqualTo("/ext/v1/recharge/quote?amount=199&operator_id=2")).willReturn(okJson("""
                {"success":true,"data":{"service":"PREPAID","operator_id":2,"amount":199,"sufficient":true,"wallet_balance":12000.00}}
                """)));

        // Categories endpoint includes active RECHARGE + roadmap categories
        var categories = fetch("/api/v1/gifts/categories", senderToken);
        assertEquals(200, categories.status(), categories.body());
        assertEquals("RECHARGE", categories.json().path("categories").get(0).path("code").asString());
        assertTrue(categories.json().path("categories").get(0).path("enabled").asBoolean());

        // 2. Create gift with idempotency + verify replay & conflict
        String createKey = unique("gift-create");
        String giftReq = JSON.writeValueAsString(Map.of(
                "category", "RECHARGE",
                "recipientPhone", recipientPhone,
                "recipientName", "Rahul",
                "occasion", "Birthday",
                "message", "Stay connected! This one's on me.",
                "payload", Map.of("operatorId", 2, "operatorName", "Jio", "amountMinor", 19900, "planSummary", "1.5GB/day · 28 days")
        ));
        String chargeId = Long.toString(System.nanoTime());
        stubCheckout(chargeId, 19900, 19900);

        var created = send("POST", "/api/v1/gifts", senderToken, giftReq, createKey);
        assertEquals(200, created.status(), created.body());
        var giftJson = created.json();
        String giftId = giftJson.path("id").asString();
        String giftCode = giftJson.path("giftCode").asString();
        String paymentId = giftJson.path("paymentId").asString();
        assertTrue(giftCode.startsWith("GFT-"));
        assertEquals("PAYMENT_PENDING", giftJson.path("status").asString());

        // Idempotent replay returns exact same gift
        var replayed = send("POST", "/api/v1/gifts", senderToken, giftReq, createKey);
        assertEquals(200, replayed.status());
        assertEquals(giftId, replayed.json().path("id").asString());

        // Reused idempotency key with different payload fails 409
        var conflict = send("POST", "/api/v1/gifts", senderToken, giftReq.replace("Rahul", "Amit"), createKey);
        assertEquals(409, conflict.status());

        // Wait for Cashfree order creation, then trigger capture webhook
        await(() -> "PENDING_PAYMENT".equals(status(paymentId)));
        gatewayEvent(paymentId, "valid");

        // Verify gift becomes READY_TO_CLAIM and payment stays FUNDED (Payonclick NOT submitted before claim!)
        await(() -> "READY_TO_CLAIM".equals(giftStatus(giftCode, senderToken)));
        assertEquals("FUNDED", status(paymentId));
        provider.verify(0, postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge")));

        // Verify public gift preview masks phone number
        var publicPreview = fetch("/api/v1/public/gifts/" + giftCode, null);
        assertEquals(200, publicPreview.status(), publicPreview.body());
        assertEquals("••••••3210", publicPreview.json().path("maskedRecipientPhone").asString());
        assertFalse(publicPreview.body().contains(recipientPhone));
        assertEquals("A MobilePay friend", publicPreview.json().path("senderName").asString());
        assertTrue(publicPreview.json().path("message").isNull());

        // Verify invitation WhatsApp template was dispatched
        await(() -> db.queryForObject(
                "SELECT count(*) FROM whatsapp_dispatch WHERE gift_id = ?::uuid AND template_name = 'gift_recharge_invitation' AND status = 'SENT'",
                Integer.class, giftId) == 1);

        // 3. Wrong-phone user cannot claim
        String wrongUserToken = loginWithPhoneOtp("9876543299").path("accessToken").asString();
        var wrongClaim = send("POST", "/api/v1/gifts/" + giftCode + "/claim", wrongUserToken, null, unique("wrong-claim"));
        assertEquals(403, wrongClaim.status(), wrongClaim.body());
        assertEquals("GIFT_PHONE_MISMATCH", wrongClaim.json().path("code").asString());

        // 4. Recipient registers via OTP with gifted number and finds pending gift
        String recipientToken = loginWithPhoneOtp(recipientPhone).path("accessToken").asString();
        var receivedList = fetch("/api/v1/gifts/received", recipientToken);
        assertEquals(200, receivedList.status(), receivedList.body());
        assertEquals(1, receivedList.json().path("pendingClaim").size());
        assertEquals(giftCode, receivedList.json().path("pendingClaim").get(0).path("giftCode").asString());

        // 5. Recipient claims gift & Payonclick fulfills recharge
        String ref = unique("pocgift");
        provider.stubFor(post(urlEqualTo("/ext/v1/recharge/recharge"))
                .willReturn(okJson(rechargeResult(paymentId, ref, "SUCCESS", false))));

        String claimKey = unique("claim-key");
        var claimed = send("POST", "/api/v1/gifts/" + giftCode + "/claim", recipientToken, null, claimKey);
        assertEquals(200, claimed.status(), claimed.body());

        // Duplicate claim with same key replays safely, different key rejects 409
        var claimReplay = send("POST", "/api/v1/gifts/" + giftCode + "/claim", recipientToken, null, claimKey);
        assertEquals(200, claimReplay.status());
        var claimSecond = send("POST", "/api/v1/gifts/" + giftCode + "/claim", recipientToken, null, unique("claim-2"));
        assertEquals(409, claimSecond.status());

        await(() -> "FULFILLED".equals(giftStatus(giftCode, recipientToken)));
        assertEquals("SUCCESS", status(paymentId));
        assertEquals(0L, db.queryForObject("SELECT sum(signed_minor) FROM ledger_posting WHERE payment_id = ?::uuid", Long.class, paymentId));
        provider.verify(1, postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge")));

        // Verify claimed & success WhatsApp templates were sent + unified notification feed has gift alerts
        await(() -> db.queryForObject(
                "SELECT count(*) FROM whatsapp_dispatch WHERE gift_id = ?::uuid AND template_name IN ('gift_recharge_claimed','gift_recharge_success') AND status = 'SENT'",
                Integer.class, giftId) == 2);
        var senderFeed = fetch("/api/v1/notifications/feed", senderToken);
        assertEquals(200, senderFeed.status());
        assertTrue(senderFeed.json().path("unreadCount").asLong() >= 1);
        assertEquals(204, send("POST", "/api/v1/notifications/read-all", senderToken, null, null).status());
        assertEquals(0L, fetch("/api/v1/notifications/feed", senderToken).json().path("unreadCount").asLong());

        // 6. Test provider failure -> automatic Cashfree refund + gift_recharge_failed template
        String failCharge = Long.toString(System.nanoTime());
        stubCheckout(failCharge, 19900, 19900);
        var failCreated = send("POST", "/api/v1/gifts", senderToken, giftReq, unique("gift-fail"));
        String failCode = failCreated.json().path("giftCode").asString();
        String failGiftId = failCreated.json().path("id").asString();
        String failPaymentId = failCreated.json().path("paymentId").asString();
        stubRefund(failPaymentId, failCharge);
        await(() -> "PENDING_PAYMENT".equals(status(failPaymentId)));
        gatewayEvent(failPaymentId, "valid");
        await(() -> "READY_TO_CLAIM".equals(giftStatus(failCode, senderToken)));

        provider.stubFor(post(urlEqualTo("/ext/v1/recharge/recharge"))
                .willReturn(okJson(rechargeResult(failPaymentId, unique("pocfail"), "FAILED", true))));
        assertEquals(200, send("POST", "/api/v1/gifts/" + failCode + "/claim", recipientToken, null, unique("claim-fail")).status());
        await(() -> "REFUNDED".equals(giftStatus(failCode, senderToken)));
        assertEquals(0L, db.queryForObject("SELECT sum(signed_minor) FROM ledger_posting WHERE payment_id = ?::uuid", Long.class, failPaymentId));
        await(() -> db.queryForObject(
                "SELECT count(*) FROM whatsapp_dispatch WHERE gift_id = ?::uuid AND template_name = 'gift_recharge_failed' AND status = 'SENT'",
                Integer.class, failGiftId) == 1);

        // 7. Test unclaimed expiry sweeper -> automatic refund
        String expCharge = Long.toString(System.nanoTime());
        stubCheckout(expCharge, 19900, 19900);
        var expCreated = send("POST", "/api/v1/gifts", senderToken, giftReq, unique("gift-exp"));
        String expCode = expCreated.json().path("giftCode").asString();
        String expGiftId = expCreated.json().path("id").asString();
        String expPaymentId = expCreated.json().path("paymentId").asString();
        stubRefund(expPaymentId, expCharge);
        await(() -> "PENDING_PAYMENT".equals(status(expPaymentId)));
        gatewayEvent(expPaymentId, "valid");
        await(() -> "READY_TO_CLAIM".equals(giftStatus(expCode, senderToken)));
        db.update("UPDATE gift_order SET expires_at = now() - interval '1 minute' WHERE id = ?::uuid", expGiftId);
        app.getBean(com.worknai.mobilepay.modules.gifts.application.GiftLifecycleWorker.class).expireDueGifts();
        await(() -> "REFUNDED".equals(giftStatus(expCode, senderToken)));
        assertEquals(409, send("POST", "/api/v1/gifts/" + expCode + "/claim", recipientToken, null, unique("claim-exp")).status());

        // 8. Test sender cancel unclaimed gift -> automatic refund
        String canCharge = Long.toString(System.nanoTime());
        stubCheckout(canCharge, 19900, 19900);
        var canCreated = send("POST", "/api/v1/gifts", senderToken, giftReq, unique("gift-can"));
        String canCode = canCreated.json().path("giftCode").asString();
        String canGiftId = canCreated.json().path("id").asString();
        String canPaymentId = canCreated.json().path("paymentId").asString();
        stubRefund(canPaymentId, canCharge);
        await(() -> "PENDING_PAYMENT".equals(status(canPaymentId)));
        gatewayEvent(canPaymentId, "valid");
        await(() -> "READY_TO_CLAIM".equals(giftStatus(canCode, senderToken)));
        var cancelled = send("POST", "/api/v1/gifts/" + canGiftId + "/cancel", senderToken, null, null);
        assertEquals(200, cancelled.status(), cancelled.body());
        assertEquals("CANCELLED", cancelled.json().path("status").asString());
        await(() -> "REFUNDED".equals(status(canPaymentId)));
        assertEquals(409, send("POST", "/api/v1/gifts/" + canCode + "/claim", recipientToken, null, unique("claim-can")).status());
    }

    private static String giftStatus(String code, String token) {
        try {
            return fetch("/api/v1/gifts/" + code, token).json().path("status").asString();
        } catch (Exception ignored) {
            return "";
        }
    }

    @Test
    void multiDeviceFcmRegistrationReassignsOnUserSwitchAndCleansUpOnSessionRevoke() throws Exception {
        var userA1 = registerAndLogin();
        var userA2 = loginWithPhoneOtp("9876500001");
        var userB = registerAndLogin();

        String token1 = "fcm_token_device_one_" + unique("t1");
        String token2 = "fcm_token_device_two_" + unique("t2");
        String sessionA1 = userA1.path("sessionId").asString();
        String accessA1 = userA1.path("accessToken").asString();
        String sessionA2 = userA2.path("sessionId").asString();
        String accessA2 = userA2.path("accessToken").asString();
        String sessionB = userB.path("sessionId").asString();
        String accessB = userB.path("accessToken").asString();

        assertEquals(204, send("PUT", "/api/v1/notifications/device", accessA1,
                JSON.writeValueAsString(Map.of("token", token1, "platform", "ANDROID",
                        "deviceId", "dev-1", "appVersion", "1.0")), null).status());
        assertEquals(204, send("PUT", "/api/v1/notifications/device", accessA2,
                JSON.writeValueAsString(Map.of("token", token2, "platform", "ANDROID",
                        "deviceId", "dev-2", "appVersion", "1.0")), null).status());
        assertEquals(1, db.queryForObject("SELECT count(*) FROM notification_device WHERE session_id = ?::uuid",
                Integer.class, sessionA1));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM notification_device WHERE session_id = ?::uuid",
                Integer.class, sessionA2));

        // Account switch on same physical token reassigns token cleanly to User B
        assertEquals(204, send("PUT", "/api/v1/notifications/device", accessB,
                JSON.writeValueAsString(Map.of("token", token1, "platform", "ANDROID",
                        "deviceId", "dev-1", "appVersion", "1.0")), null).status());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM notification_device WHERE session_id = ?::uuid",
                Integer.class, sessionA1));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM notification_device WHERE session_id = ?::uuid",
                Integer.class, sessionB));

        // Re-register device 1 for User A1 and verify revoking session removes device immediately without touching A2
        assertEquals(204, send("PUT", "/api/v1/notifications/device", accessA1,
                JSON.writeValueAsString(Map.of("token", token1, "platform", "ANDROID",
                        "deviceId", "dev-1", "appVersion", "1.0")), null).status());
        assertEquals(204, send("DELETE", "/api/v1/auth/sessions/" + sessionA1, accessA1, null, null).status());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM notification_device WHERE session_id = ?::uuid",
                Integer.class, sessionA1));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM notification_device WHERE session_id = ?::uuid",
                Integer.class, sessionA2));
        assertEquals(204, send("DELETE", "/api/v1/notifications/device", accessA2, null, null).status());
        assertEquals(204, send("DELETE", "/api/v1/notifications/device", accessB, null, null).status());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM notification_device WHERE session_id = ?::uuid",
                Integer.class, sessionB));
    }

    private static JsonNode loginWithPhoneOtp(String tenDigitPhone) throws Exception {
        var smsCode = new java.util.concurrent.atomic.AtomicReference<String>();
        provider.stubFor(get(urlPathEqualTo("/sms")).willReturn(okJson("{\"status\":\"000\"}")));
        var req = send("POST", "/api/v1/auth/otp/request", null,
                JSON.writeValueAsString(Map.of("phone", tenDigitPhone)), null);
        assertEquals(202, req.status(), req.body());
        String challengeId = req.json().path("challengeId").asString();
        var smsReq = provider.getAllServeEvents().stream()
                .map(e -> e.getRequest().getUrl())
                .filter(u -> u.startsWith("/sms?") && u.contains(tenDigitPhone))
                .findFirst().orElseThrow();
        var decoded = java.net.URLDecoder.decode(smsReq, java.nio.charset.StandardCharsets.UTF_8);
        var m = java.util.regex.Pattern.compile("code is ([0-9]{6})").matcher(decoded);
        assertTrue(m.find(), "OTP not found in SMS URL: " + decoded);
        smsCode.set(m.group(1));
        var verify = send("POST", "/api/v1/auth/otp/verify", null,
                JSON.writeValueAsString(Map.of("challengeId", challengeId, "code", smsCode.get(), "deviceName", "Test Phone")), null);
        assertEquals(200, verify.status(), verify.body());
        return verify.json();
    }

    private static void stubCheckout(String charge, int expectedAmount, int capturedAmount) {
        String order = """
                {"order_id":"%s","order_amount":%s,"order_currency":"INR","payment_session_id":"test-session","order_status":"ACTIVE"}
                """;
        var amount = java.math.BigDecimal.valueOf(expectedAmount, 2);
        gateway.stubFor(post(urlEqualTo("/pg/orders")).withHeader("x-client-id", equalTo("test-client"))
                .withHeader("x-api-version", equalTo("2025-01-01"))
                .withRequestBody(matchingJsonPath("$.order_meta.notify_url", equalTo("https://example.test/webhooks/cashfree")))
                .willReturn(okJson(order.formatted("{{jsonPath request.body '$.order_id'}}", amount))
                .withTransformers("response-template")));
        gateway.stubFor(get(urlMatching("/pg/orders/[a-f0-9-]+")).willReturn(okJson(order.replace("ACTIVE", "PAID").formatted("{{request.pathSegments.[2]}}", amount)).withTransformers("response-template")));
        gateway.stubFor(get(urlMatching("/pg/orders/[a-f0-9-]+/refunds")).willReturn(okJson("[]")));
        String captured = """
                {"cf_payment_id":"%s","order_id":"{{request.pathSegments.[2]}}","payment_amount":%s,"payment_currency":"INR",
                "payment_status":"SUCCESS","is_captured":true}
                """.formatted(charge, java.math.BigDecimal.valueOf(capturedAmount, 2));
        gateway.stubFor(get(urlMatching("/pg/orders/[a-f0-9-]+/payments")).willReturn(okJson("[" + captured + "]").withTransformers("response-template")));
        gateway.stubFor(get(urlMatching("/pg/orders/[a-f0-9-]+/payments/" + charge)).willReturn(okJson(captured).withTransformers("response-template")));
    }

    private static void stubRefund(String id, String capture) {
        gateway.stubFor(post(urlEqualTo("/pg/orders/" + id + "/refunds")).withHeader("x-idempotency-key", matching("[a-f0-9-]{36}"))
                .willReturn(okJson("""
                        {"refund_id":"%s","cf_payment_id":"%s","order_id":"%s","refund_currency":"INR","refund_amount":199,"refund_status":"SUCCESS"}
                        """.formatted(id, capture, id))));
    }

    private static String rechargeResult(String id, String ref, String status, boolean refunded) {
        return """
                {"success":true,"data":{"reference_id":"%s","client_reference":"%s","status":"%s","refunded":%s,
                "service":"PREPAID","operator_id":2,"number":"9876543210","amount":199.0,"total_debit":199,
                "operator_ref":"OP123"}}
                """.formatted(ref, id, status, refunded);
    }

    private static void gatewayEvent(String order, String type) {
        signedEvent("""
                {"type":"PAYMENT_SUCCESS_WEBHOOK","data":{"order":{"order_id":"%s"}}}
                """.formatted(order), type.equals("valid"));
    }

    private static void signedEvent(String body, boolean valid) {
        String timestamp = Long.toString(System.currentTimeMillis());
        String signature = Base64.getEncoder().encodeToString(java.util.HexFormat.of().parseHex(Crypto.hmac(GATEWAY_WEBHOOK, Crypto.utf8(timestamp + body))));
        var reply = submit("POST", "/webhooks/cashfree", body, Map.of(
                "x-webhook-timestamp", timestamp, "x-webhook-signature", valid ? signature : "bad")).join();
        assertEquals(valid ? 200 : 401, reply.status(), reply.body());
    }

    private static String provisionStaff(String role) throws Exception {
        String subject = unique("staff");
        db.update("INSERT INTO admin_staff (issuer, subject, role) VALUES (?, ?, ?)", staffIssuer, subject, role);
        return staffToken(subject, staffIssuer, STAFF_AUDIENCE, STAFF_ACR, "at+jwt", Instant.now());
    }

    private static String staffToken(String subject, String issuer, String audience, String acr, String type, Instant issued)
            throws Exception {
        var claims = new JWTClaimsSet.Builder().subject(subject).issuer(issuer).audience(audience)
                .issueTime(Date.from(issued)).expirationTime(Date.from(issued.plusSeconds(600))).claim("acr", acr).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(staffKey.getKeyID())
                .type(new JOSEObjectType(type)).build(), claims);
        jwt.sign(new RSASSASigner(staffKey));
        return jwt.serialize();
    }

    private static JsonNode registerAndLogin() throws Exception {
        String email = unique("customer") + "@example.test";
        String password = "local-test-only!2026";
        var reply = send("POST", "/api/v1/auth/register", null,
                JSON.writeValueAsString(Map.of("email", email, "password", password, "displayName", "Test")), null);
        assertEquals(202, reply.status(), reply.body());
        reply = send("POST", "/api/v1/auth/login", null,
                JSON.writeValueAsString(Map.of("email", email, "password", password, "deviceName", "Test phone")), null);
        assertEquals(200, reply.status(), reply.body());
        return reply.json();
    }

    private static String fundedCustomer() throws Exception {
        var user = registerAndLogin();
        String token = user.path("accessToken").asString();
        String id = fetch("/api/v1/me", token).json().path("id").asString();
        db.update("UPDATE customer_account SET phone = ? WHERE id=?::uuid",
                "+919" + String.format("%09d", Math.floorMod(System.nanoTime(), 1000000000L)), id);
        return token;
    }

    private static Reply fetch(String path, String token) throws Exception {
        return send("GET", path, token, null, null);
    }

    private static Reply send(String method, String path, String token, String body, String key) throws Exception {
        return sendAsync(method, path, token, body, key).get();
    }

    private static CompletableFuture<Reply> sendAsync(String method, String path, String token, String body, String key) {
        var headers = new java.util.HashMap<String, String>();
        if (token != null) headers.put("Authorization", "Bearer " + token);
        if (key != null) headers.put("Idempotency-Key", key);
        return submit(method, path, body, headers);
    }

    private static CompletableFuture<Reply> submit(String method, String path, String body, Map<String, String> headers) {
        var request = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(15)).method(method,
                body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) request.header("Content-Type", "application/json");
        headers.forEach(request::header);
        return HTTP.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> new Reply(response.statusCode(), response.body()));
    }

    private static String unique(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String status(String id) {
        return db.queryForObject("SELECT status FROM payment WHERE id=?::uuid", String.class, id);
    }

    private static void advance(String id) {
        db.update("UPDATE payment_work SET run_at=now() WHERE payment_id=?::uuid AND lease_token IS NULL", id);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        do {
            if (condition.getAsBoolean()) return;
            Thread.sleep(80);
        } while (System.nanoTime() < deadline);
        fail("Timed out waiting for payment state");
    }

    private record Reply(int status, String body) {
        JsonNode json() {
            return JSON.readTree(body);
        }
    }
}
