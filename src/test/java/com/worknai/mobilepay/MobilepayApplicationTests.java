package com.worknai.mobilepay;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.config.PayloadEncryption;
import com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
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

    @BeforeAll
    static void start() {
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
        app = (WebServerApplicationContext) new SpringApplicationBuilder(MobilepayApplication.class).profiles("local").run(
                "--server.port=0", "--spring.datasource.url=" + dbUrl, "--spring.datasource.username=" + user,
                "--spring.datasource.password=" + password, "--spring.data.redis.url=" + redisUrl,
                "--mobilepay.data-key=" + Base64.getEncoder().encodeToString(new byte[32]), "--mobilepay.money-enabled=true",
                "--mobilepay.rabbit-enabled=" + rabbitEnabled, "--management.health.rabbit.enabled=" + rabbitEnabled,
                "--spring.rabbitmq.addresses=" + (rabbitEnabled ? rabbitUrl : "amqp://guest:guest@127.0.0.1:5672"),
                "--mobilepay.mail-from=integration@example.test",
                "--mobilepay.worker.interval=150", "--mobilepay.payonclick.url=" + provider.baseUrl(),
                "--mobilepay.payonclick.key-id=pk_integration_test", "--mobilepay.payonclick.signing-secret=" + PROVIDER_KEY,
                "--mobilepay.payonclick.tpin=4123", "--mobilepay.payonclick.webhook-secret=" + PROVIDER_WEBHOOK,
                "--mobilepay.razorpay.url=" + gateway.baseUrl(), "--mobilepay.razorpay.key-id=rzp_test_public",
                "--mobilepay.razorpay.key-secret=test-gateway-key", "--mobilepay.razorpay.webhook-secret=" + GATEWAY_WEBHOOK);
        origin = "http://127.0.0.1:" + app.getWebServer().getPort();
        db = app.getBean(JdbcTemplate.class);
    }

    @AfterAll
    static void stop() {
        if (app != null) ((org.springframework.context.ConfigurableApplicationContext) app).close();
        if (provider != null) provider.stop();
        if (gateway != null) gateway.stop();
        if (rabbit != null) rabbit.stop();
        if (redis != null) redis.stop();
        if (postgres != null) postgres.stop();
    }

    @BeforeEach
    void clearStubs() {
        provider.resetAll();
        gateway.resetAll();
    }

    @Test
    void authenticatesRotatesRevokesAndProtectsAdminEndpoints() throws Exception {
        assertEquals(401, fetch("/api/v1/me", null).status());
        JsonNode tokens = registerAndLogin();
        String access = tokens.path("accessToken").asString();
        assertEquals(200, fetch("/api/v1/me", access).status());
        assertEquals(403, fetch("/api/v1/admin/provider/balance", access).status());
        assertEquals(200, fetch("/v3/api-docs", null).status());
        String refreshBody = JSON.writeValueAsString(Map.of("token", tokens.path("refreshToken").asString()));
        var rotated = send("POST", "/api/v1/auth/refresh", null, refreshBody, null);
        assertEquals(200, rotated.status());
        assertEquals(401, fetch("/api/v1/me", access).status());
        assertEquals(401, send("POST", "/api/v1/auth/refresh", null, refreshBody, null).status());
        assertEquals(401, fetch("/api/v1/me", rotated.json().path("accessToken").asString()).status());
        assertEquals(413, send("POST", "/webhooks/razorpay", null, "x".repeat(65537), null).status());
    }

    @Test
    void emailVerificationTokenBelongsToOneCustomerAndIsSingleUse() throws Exception {
        String user = registerAndLogin().path("accessToken").asString();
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
        String user = registerAndLogin().path("accessToken").asString();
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
        String order = unique("order_");
        String charge = unique("pay_");
        String ref = unique("RCG");
        stubCheckout(order, charge, 19900, 19900);
        stubQuote();
        String user = registerAndLogin().path("accessToken").asString();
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
        gatewayEvent(order, "valid");
        await(() -> status(id).equals("SUCCESS"));
        gateway.verify(1, postRequestedFor(urlEqualTo("/v1/orders"))
                .withRequestBody(matchingJsonPath("$.receipt", equalTo(id))));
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
        UUID adminId = UUID.fromString(fetch("/api/v1/me", foreign).json().path("id").asString());
        db.update("UPDATE customer_account SET role='ADMIN' WHERE id=?", adminId);
        String reconcile = "/api/v1/admin/reconciliation";
        assertEquals(3, fetch(reconcile + "/" + id + "/coverage", foreign).json().path("missingEvidence").size());
        String bankLine = JSON.writeValueAsString(Map.of("source", "BANK", "status", "SETTLED",
                "paymentId", id, "evidenceId", unique("settled"), "externalReference", charge,
                "amountMinor", 19900, "occurredAt", "2026-01-01T00:00:00Z"));
        var matching = send("POST", reconcile + "/evidence", foreign, bankLine, null);
        assertEquals(200, matching.status(), matching.body());
        assertEquals("MATCHED", matching.json().path("match").asString());
        assertEquals("MATCHED", send("POST", reconcile + "/evidence", foreign, bankLine, null).json().path("match").asString());
        assertEquals(409, send("POST", reconcile + "/evidence", foreign, bankLine.replace("19900", "19800"), null).status());
        assertEquals(2, fetch(reconcile + "/" + id + "/coverage", foreign).json().path("missingEvidence").size());
        if (rabbitEnabled) {
            await(() -> db.queryForObject("""
                    SELECT count(*) FROM outbox_event WHERE payment_id=?::uuid AND event_type='SUCCESS' AND published_at IS NOT NULL
                    """, Integer.class, id) == 1);
        }
        assertEquals(1, fetch("/api/v1/transactions?limit=1", user).json().path("transactions").size());
    }

    @Test
    void billFetchTokenIsScopedAndUncertainSubmissionIsRecoveredByOriginalReference() throws Exception {
        String order = unique("order_");
        String charge = unique("pay_");
        String ref = unique("BBP");
        stubCheckout(order, charge, 110250, 110250);
        provider.stubFor(post(urlEqualTo("/ext/v1/bbps/bill/fetch")).willReturn(okJson("""
                {"success":true,"data":{"biller_id":"RELI00000MUM03","biller_name":"Adani Electricity",
                "bill_token":"opaque-provider-token","allow_manual_amount":false,"fetch_status":"SUCCESS",
                "bill":{"bill_amount":1102.50,"minimum_due":""},"expires_in":900}}
                """)));
        String user = registerAndLogin().path("accessToken").asString();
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
        gatewayEvent(order, "valid");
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
    }

    @Test
    void confirmedProviderFailureRefundsOnlyTheVerifiedCapture() throws Exception {
        String order = unique("order_");
        String charge = unique("pay_");
        String refund = unique("rfnd_");
        stubCheckout(order, charge, 19900, 19900);
        stubQuote();
        String user = registerAndLogin().path("accessToken").asString();
        var created = send("POST", "/api/v1/recharge/payments", user, """
                {"operatorId":2,"number":"9876543210","amountMinor":19900}
                """, unique("refund"));
        assertEquals(202, created.status(), created.body());
        String id = created.json().path("id").asString();
        provider.stubFor(post(urlEqualTo("/ext/v1/recharge/recharge")).willReturn(okJson(
                rechargeResult(id, unique("RCG"), "FAILED", true))));
        gateway.stubFor(post(urlEqualTo("/v1/payments/" + charge + "/refund"))
                .withHeader("X-Refund-Idempotency", equalTo(id))
                .willReturn(okJson("""
                        {"id":"%s","entity":"refund","payment_id":"%s","currency":"INR",
                        "amount":19900,"receipt":"%s","status":"processed"}
                        """.formatted(refund, charge, id))));
        await(() -> status(id).equals("PENDING_PAYMENT"));
        gatewayEvent(order, "valid");
        await(() -> status(id).equals("REFUNDED"));
        gateway.verify(1, postRequestedFor(urlEqualTo("/v1/payments/" + charge + "/refund")));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM ledger_journal WHERE payment_id=?::uuid AND event_type='CUSTOMER_REFUND'
                """, Integer.class, id));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM ledger_journal WHERE payment_id=?::uuid AND event_type='PROVIDER_REVERSAL'
                """, Integer.class, id));
    }

    @Test
    void dthOrderRecoversAnUncertainRazorpayCreateByReceipt() throws Exception {
        String order = unique("order_");
        provider.stubFor(get(urlPathEqualTo("/ext/v1/recharge/quote"))
                .withQueryParam("operator_id", equalTo("104"))
                .willReturn(okJson("""
                        {"success":true,"data":{"operator_id":104,"service":"DTH","amount":350,"sufficient":true}}
                        """)));
        gateway.stubFor(post(urlEqualTo("/v1/orders")).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));
        String user = registerAndLogin().path("accessToken").asString();
        var created = send("POST", "/api/v1/dth/payments", user, """
                {"operatorId":104,"number":"1234567890","amountMinor":35000}
                """, unique("dth"));
        assertEquals(202, created.status(), created.body());
        String id = created.json().path("id").asString();
        gateway.stubFor(get(urlPathEqualTo("/v1/orders")).withQueryParam("receipt", equalTo(id)).willReturn(okJson("""
                {"items":[{"id":"%s","entity":"order","amount":35000,"currency":"INR","receipt":"%s"}]}
                """.formatted(order, id))));
        await(() -> "LOOKUP_ORDER".equals(db.queryForObject("""
                SELECT (SELECT stage FROM payment_work WHERE payment_id=?::uuid AND lease_token IS NULL)
                """, String.class, id)));
        advance(id);
        await(() -> status(id).equals("PENDING_PAYMENT"));
        assertEquals(order, fetch("/api/v1/transactions/" + id, user).json().path("checkoutOrderId").asString());
        gateway.verify(1, postRequestedFor(urlEqualTo("/v1/orders"))
                .withRequestBody(matchingJsonPath("$.receipt", equalTo(id))));
        provider.verify(0, postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge")));
    }

    @Test
    void wrongGatewayAmountNeverDispatchesProviderAndForgedWebhookIsRejected() throws Exception {
        String order = unique("order_");
        stubCheckout(order, unique("pay_"), 19900, 19800);
        stubQuote();
        String user = registerAndLogin().path("accessToken").asString();
        var created = send("POST", "/api/v1/recharge/payments", user, """
                {"operatorId":2,"number":"9876543210","amountMinor":19900}
                """, unique("mismatch"));
        assertEquals(202, created.status(), created.body());
        String id = created.json().path("id").asString();
        await(() -> status(id).equals("PENDING_PAYMENT"));
        gatewayEvent(order, "forged");
        gatewayEvent(order, "valid");
        await(() -> "REVIEW".equals(db.queryForObject("SELECT stage FROM payment_work WHERE payment_id=?::uuid", String.class, id)));
        provider.verify(0, postRequestedFor(urlEqualTo("/ext/v1/recharge/recharge")));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM ledger_journal WHERE payment_id=?::uuid", Integer.class, id));
    }

    private static void stubQuote() {
        provider.stubFor(get(urlPathEqualTo("/ext/v1/recharge/quote")).withQueryParam("amount", equalTo("199"))
                .withQueryParam("operator_id", equalTo("2")).willReturn(okJson("""
                        {"success":true,"data":{"operator_id":2,"service":"PREPAID","amount":199,
                        "sufficient":true,"wallet_balance":12000.00}}
                        """)));
    }

    private static void stubCheckout(String order, String charge, int expectedAmount, int capturedAmount) {
        gateway.stubFor(post(urlEqualTo("/v1/orders")).willReturn(okJson("""
                {"id":"%s","entity":"order","amount":%d,"currency":"INR","receipt":"{{jsonPath request.body '$.receipt'}}"}
                """.formatted(order, expectedAmount)).withTransformers("response-template")));
        String captured = """
                {"id":"%s","entity":"payment","order_id":"%s","amount":%d,"currency":"INR",
                "status":"captured","captured":true,"amount_refunded":0}
                """.formatted(charge, order, capturedAmount);
        gateway.stubFor(get(urlEqualTo("/v1/orders/" + order + "/payments")).willReturn(okJson("{\"items\":[" + captured + "]}")));
        gateway.stubFor(get(urlEqualTo("/v1/payments/" + charge)).willReturn(okJson(captured)));
    }

    private static String rechargeResult(String id, String ref, String status, boolean refunded) {
        return """
                {"success":true,"data":{"reference_id":"%s","client_reference":"%s","status":"%s","refunded":%s,
                "service":"PREPAID","operator_id":2,"number":"9876543210","amount":199.0,"total_debit":199,
                "operator_ref":"OP123"}}
                """.formatted(ref, id, status, refunded);
    }

    private static void gatewayEvent(String order, String type) {
        String body = """
                {"event":"payment.captured","payload":{"payment":{"entity":{"order_id":"%s"}}}}
                """.formatted(order);
        boolean valid = type.equals("valid");
        var reply = submit("POST", "/webhooks/razorpay", body, Map.of(
                "X-Razorpay-Event-Id", UUID.randomUUID().toString(),
                "X-Razorpay-Signature", valid ? Crypto.hmac(GATEWAY_WEBHOOK, Crypto.utf8(body)) : "bad")).join();
        assertEquals(valid ? 204 : 401, reply.status(), reply.body());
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
