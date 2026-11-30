package com.worknai.mobilepay.config;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mobilepay.whatsapp")
public record WhatsAppProperties(boolean enabled, String accessToken, String phoneNumberId,
                                 String apiVersion, URI baseUrl, String giftBaseUrl) {
    public WhatsAppProperties {
        accessToken = accessToken == null ? "" : accessToken.strip();
        phoneNumberId = phoneNumberId == null ? "" : phoneNumberId.strip();
        apiVersion = (apiVersion == null || apiVersion.isBlank()) ? "v21.0" : apiVersion.strip();
        baseUrl = baseUrl == null ? URI.create("https://graph.facebook.com") : baseUrl;
        giftBaseUrl = (giftBaseUrl == null || giftBaseUrl.isBlank())
                ? "https://mobilepay.cafe"
                : giftBaseUrl.strip().replaceAll("/+$", "");
    }

    public boolean configured() {
        return enabled && !accessToken.isBlank() && !phoneNumberId.isBlank();
    }
}
