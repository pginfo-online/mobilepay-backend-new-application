package com.worknai.mobilepay.config;

import java.net.URI;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mobilepay")
public record MobilePayProperties(String dataKey, boolean moneyEnabled, boolean newOrdersEnabled, boolean requireVerifiedEmail, String mailFrom, Payonclick payonclick,
                                  Cashfree cashfree, Worker worker, boolean rabbitEnabled, Cloudinary cloudinary, Risk risk,
                                  Cors cors) {
    public MobilePayProperties {
        cors = cors == null ? new Cors(List.of()) : cors;
    }

    public record Payonclick(URI url, String keyId, String signingSecret, String tpin, String webhookSecret,
                             int requestsPerMinute) {
        public boolean configured() {
            return !keyId.isBlank() && !signingSecret.isBlank();
        }
    }

    public record Cashfree(String environment, String keyId, String keySecret, URI sandboxLoopback, URI webhookUrl) {
        public Cashfree {
            if (webhookUrl != null && (!"https".equals(webhookUrl.getScheme()) || webhookUrl.getHost() == null
                    || webhookUrl.getUserInfo() != null || webhookUrl.getFragment() != null)) {
                throw new IllegalStateException("CASHFREE_WEBHOOK_URL must be an HTTPS callback URL");
            }
        }

        public URI url() {
            return switch (environment) {
                case "production" -> URI.create("https://api.cashfree.com");
                case "sandbox" -> {
                    if (sandboxLoopback == null) yield URI.create("https://sandbox.cashfree.com");
                    if (!"127.0.0.1".equals(sandboxLoopback.getHost())) throw new IllegalStateException("Invalid sandbox loopback");
                    yield sandboxLoopback;
                }
                default -> throw new IllegalStateException("Invalid CASHFREE_ENVIRONMENT");
            };
        }
    }

    public record Cloudinary(String name, String key, String secret) {
        public boolean configured() {
            return !name.isBlank() && !key.isBlank() && !secret.isBlank();
        }
    }

    public record Risk(int dailyOrderLimit, long dailyAmountLimitMinor) {}

    public record Worker(boolean enabled, int concurrency) {}

    public record Cors(List<String> allowedOrigins) {
        public Cors {
            allowedOrigins = allowedOrigins == null ? List.of()
                    : allowedOrigins.stream().map(String::strip).filter(origin -> !origin.isEmpty()).toList();
        }
    }
}
