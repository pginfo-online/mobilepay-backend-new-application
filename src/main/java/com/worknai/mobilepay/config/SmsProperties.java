package com.worknai.mobilepay.config;

import java.net.URI;
import java.util.Base64;
import java.util.stream.Stream;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mobilepay.sms")
public record SmsProperties(boolean enabled, boolean simulate, int cooldownSeconds, URI url, String mobile, String password, String entityId,
                            String templateId, String apiKey, String senderId, String otpKey, int hourlyLimit) {
    public SmsProperties {
        if (enabled && (simulate || cooldownSeconds < 30 || cooldownSeconds > 300 || url == null || url.getHost() == null || url.getRawQuery() != null || url.getUserInfo() != null
                || url.getFragment() != null || hourlyLimit < 1 || Stream.of(mobile, password, entityId, templateId,
                apiKey, senderId, otpKey).anyMatch(s -> s == null || s.isBlank()))) {
            throw new IllegalStateException("Incomplete mobilepay.sms configuration");
        }
        if (enabled && Base64.getDecoder().decode(otpKey).length != 32) {
            throw new IllegalStateException("SMS_OTP_KEY must encode 32 random bytes");
        }
    }
}
