package com.worknai.mobilepay.modules.identity.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.config.SmsProperties;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.infrastructure.http.ProviderHttp;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class OtpSms {
    private static final Logger LOG = LoggerFactory.getLogger(OtpSms.class);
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
                "msg", config.message(code), "peid", config.entityId(), "templateid", config.templateId(),
                "restype", "json", "apikey", config.apiKey(), "senderid", config.senderId());
        var builder = UriComponentsBuilder.fromUri(config.url());
        values.keySet().forEach(key -> builder.queryParam(key, "{" + key + "}"));
        var headers = new HttpHeaders();
        if (!config.gatewayHost().isEmpty()) {
            // The URL supplies the TLS identity. Some SMSIdea accounts are routed by their branded HTTP host.
            headers.set(HttpHeaders.HOST, config.gatewayHost());
        }
        try {
            channel.call(HttpMethod.GET, builder.encode().buildAndExpand(values).toUri(), headers, new byte[0], reply -> {
                String status = reply.json().path("status").asString("");
                if (reply.status() / 100 != 2 || !"000".equals(status)) {
                    LOG.warn("SMS gateway rejected verification delivery. httpStatus={} gatewayStatus={}",
                            reply.status(), status.matches("[0-9]{3}") ? status : "unknown");
                    throw new ProviderFailure(502, "SMS_REJECTED", false);
                }
                return reply.json();
            });
        } catch (ProviderFailure failure) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "SMS_DELIVERY_FAILED");
        }
    }
}
