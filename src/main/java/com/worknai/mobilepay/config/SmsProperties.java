package com.worknai.mobilepay.config;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.stream.Stream;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mobilepay.sms")
public record SmsProperties(boolean enabled, boolean simulate, int cooldownSeconds, URI url, String mobile, String password, String entityId,
                            String templateId, String apiKey, String senderId, String otpKey, int hourlyLimit,
                            String defaultAppHash, String messageTemplate, Integer codeLength, String gatewayHost) {
    public static final String LEGACY_TEMPLATE = "Dear User, PGInfo login verification code is {code}. This OTP is valid for 5 minutes. Do not share this OTP with anyone. - PGInfo";
    public static final String RETRIEVER_TEMPLATE = "<#> Dear User, aiBus login verification code is {code}. Valid for 5 minutes. Do not share.\n\n{appHash}";

    public SmsProperties {
        if (enabled && (simulate || cooldownSeconds < 30 || cooldownSeconds > 300 || url == null || url.getHost() == null || url.getRawQuery() != null || url.getUserInfo() != null
                || url.getFragment() != null || hourlyLimit < 1 || Stream.of(mobile, password, entityId, templateId,
                apiKey, senderId, otpKey).anyMatch(s -> s == null || s.isBlank()))) {
            throw new IllegalStateException("Incomplete mobilepay.sms configuration");
        }
        if (enabled && Base64.getDecoder().decode(otpKey).length != 32) {
            throw new IllegalStateException("SMS_OTP_KEY must encode 32 random bytes");
        }
        gatewayHost = gatewayHost == null ? "" : gatewayHost.strip();
        if (enabled && !gatewayHost.isEmpty() && (!"https".equals(url.getScheme())
                || !gatewayHost.matches("(?i)[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+"))) {
            throw new IllegalStateException("SMS_GATEWAY_HOST requires an HTTPS gateway and a DNS hostname");
        }
        defaultAppHash = defaultAppHash == null ? "" : defaultAppHash.strip();
        boolean retriever = !defaultAppHash.isEmpty();
        codeLength = codeLength == null ? (retriever ? 6 : 4) : codeLength;
        if (enabled && codeLength != 4 && codeLength != 6) {
            throw new IllegalStateException("OTP_LENGTH must be 4 or 6");
        }
        if (messageTemplate == null || messageTemplate.isBlank()) {
            messageTemplate = retriever ? RETRIEVER_TEMPLATE : LEGACY_TEMPLATE;
        } else {
            messageTemplate = messageTemplate.replace("\\n", "\n");
        }
        if (enabled && (!messageTemplate.contains("verification code is {code}")
                || messageTemplate.indexOf("{code}") != messageTemplate.lastIndexOf("{code}")
                || retriever && (!defaultAppHash.matches("[A-Za-z0-9+/]{11}") || !messageTemplate.endsWith("\n{appHash}")
                    || messageTemplate.indexOf("{appHash}") != messageTemplate.lastIndexOf("{appHash}")
                    || render(messageTemplate, "0".repeat(codeLength), defaultAppHash).getBytes(StandardCharsets.UTF_8).length > 140)
                || !retriever && messageTemplate.contains("{appHash}"))) {
            throw new IllegalStateException("Invalid approved OTP message template or Android app hash");
        }
    }

    public String message(String code) {
        return render(messageTemplate, code, defaultAppHash);
    }

    private static String render(String template, String code, String hash) {
        return template.replace("{code}", code).replace("{appHash}", hash);
    }
}
