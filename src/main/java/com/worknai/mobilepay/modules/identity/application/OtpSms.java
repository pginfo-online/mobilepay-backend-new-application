package com.worknai.mobilepay.modules.identity.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.config.SmsProperties;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class OtpSms {
    private static final String TEMPLATE = "Dear User, PGInfo login verification code is %s. This OTP is valid for 5 minutes. Do not share this OTP with anyone. - PGInfo";
    private final SmsProperties config;
    private final ProviderHttp.Channel channel;

    OtpSms(SmsProperties config, ProviderHttp.Transport transport, Environment environment) {
        this.config = config;
        this.channel = transport.channel("otp-sms");
        if (config.enabled()) {
            var uri = config.url();
            boolean localTest = environment.matchesProfiles("local & !prod & !staging")
                    && "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
            if (!"https".equals(uri.getScheme()) && !localTest) {
                throw new IllegalStateException("SMS gateway requires an HTTPS URL");
            }
        }
    }

    void send(String phone, String code) {
        var values = Map.of("mobile", config.mobile(), "pass", config.password(), "to", phone.substring(3),
                "msg", TEMPLATE.formatted(code), "peid", config.entityId(), "templateid", config.templateId(),
                "restype", "json", "apikey", config.apiKey(), "senderid", config.senderId());
        var builder = UriComponentsBuilder.fromUri(config.url());
        values.keySet().forEach(key -> builder.queryParam(key, "{" + key + "}"));
        try {
            channel.call(HttpMethod.GET, builder.encode().buildAndExpand(values).toUri(), new HttpHeaders(), new byte[0], reply -> {
                if (reply.status() / 100 != 2 || reply.json() == null || !"000".equals(reply.json().path("status").asString(""))) {
                    throw new ProviderFailure(502, "SMS_REJECTED", false);
                }
                return reply.json();
            });
        } catch (ProviderFailure failure) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "SMS_DELIVERY_FAILED");
        }
    }
}
