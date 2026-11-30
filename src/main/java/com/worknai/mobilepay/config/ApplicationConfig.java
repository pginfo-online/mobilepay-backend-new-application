package com.worknai.mobilepay.config;

import java.net.URI;
import java.time.Clock;
import java.util.Base64;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration
class ApplicationConfig {
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    DataKey dataKey(MobilePayProperties properties, Environment environment) {
        boolean publicDeployment = environment.matchesProfiles("prod | staging");
        byte[] key;
        try {
            key = Base64.getDecoder().decode(properties.dataKey().strip());
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("MOBILEPAY_DATA_KEY must be a base64 encoded 32-byte key", exception);
        }
        if (key.length != 0 && key.length != 32 || key.length == 0 && (publicDeployment || properties.moneyEnabled())) {
            throw new IllegalStateException("MOBILEPAY_DATA_KEY must be a base64 encoded 32-byte key");
        }
        validateOrigin(properties.payonclick().url(), publicDeployment);
        validateOrigin(properties.cashfree().url(), publicDeployment);
        for (String origin : properties.cors().allowedOrigins()) {
            if ("*".equals(origin)) {
                throw new IllegalStateException("Wildcard CORS origin is not allowed");
            }
            validateOrigin(URI.create(origin), environment.matchesProfiles("prod"));
        }
        if (properties.worker().concurrency() < 1 || properties.worker().concurrency() > 32
                || properties.payonclick().requestsPerMinute() < 1
                || properties.risk().dailyOrderLimit() < 1 || properties.risk().dailyAmountLimitMinor() < 100) {
            throw new IllegalStateException("Invalid worker concurrency or Payonclick quota");
        }
        if (properties.moneyEnabled() && (!properties.payonclick().configured()
                || !properties.payonclick().tpin().matches("[0-9]{4,8}")
                || properties.cashfree().keyId().isBlank() || properties.cashfree().keySecret().isBlank()
                || properties.payonclick().webhookSecret().isBlank())) {
            throw new IllegalStateException("Money movement requires Payonclick and Cashfree credentials and webhook secrets");
        }
        if (properties.moneyEnabled() && properties.requireVerifiedEmail()
                && (properties.mailFrom().isBlank() || environment.getProperty("spring.mail.host", "").isBlank())) {
            throw new IllegalStateException("Verified email requires SMTP and MOBILEPAY_MAIL_FROM");
        }
        if (properties.cloudinary().configured() && !properties.cloudinary().name().matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalStateException("Invalid Cloudinary cloud name");
        }
        return new DataKey(key);
    }

    @Bean
    @org.springframework.context.annotation.Primary
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("mobilepay-scheduled-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(25);
        return scheduler;
    }

    @Bean
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler receiptScheduler() {
        var scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("mobilepay-receipts-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(25);
        return scheduler;
    }

    @Bean
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler notificationScheduler() {
        var scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("mobilepay-notifications-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(25);
        return scheduler;
    }

    private static void validateOrigin(URI origin, boolean requireTls) {
        Set<String> schemes = requireTls ? Set.of("https") : Set.of("https", "http");
        if (origin.getScheme() == null || !schemes.contains(origin.getScheme()) || origin.getHost() == null
                || origin.getUserInfo() != null || origin.getQuery() != null || origin.getFragment() != null
                || !(origin.getPath().isEmpty() || origin.getPath().equals("/"))) {
            throw new IllegalStateException("Provider URL must be an HTTP origin with TLS in staging and production");
        }
    }

    record DataKey(byte[] bytes) {}
}
