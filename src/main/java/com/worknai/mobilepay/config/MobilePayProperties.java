package com.worknai.mobilepay.config;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mobilepay")
public record MobilePayProperties(String dataKey, boolean moneyEnabled, boolean newOrdersEnabled, boolean requireVerifiedEmail, String mailFrom, Payonclick payonclick,
                                  Razorpay razorpay, Worker worker, boolean rabbitEnabled, Cloudinary cloudinary, Risk risk) {
    public record Payonclick(URI url, String keyId, String signingSecret, String tpin, String webhookSecret,
                             int requestsPerMinute) {
        public boolean configured() {
            return !keyId.isBlank() && !signingSecret.isBlank();
        }
    }

    public record Razorpay(URI url, String keyId, String keySecret, String webhookSecret) {}

    public record Cloudinary(String name, String key, String secret) {
        public boolean configured() {
            return !name.isBlank() && !key.isBlank() && !secret.isBlank();
        }
    }

    public record Risk(int dailyOrderLimit, long dailyAmountLimitMinor) {}

    public record Worker(boolean enabled, int concurrency) {}
}
