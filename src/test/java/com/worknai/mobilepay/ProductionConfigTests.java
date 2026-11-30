package com.worknai.mobilepay;

import static org.junit.jupiter.api.Assertions.*;

import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.modules.admin.application.LocalStaffPasswords;
import java.net.URI;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class ProductionConfigTests {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfig.class);

    @Test
    void bindsEmptyCorsOriginsSafelyByDefault() {
        runner.withPropertyValues(
                "mobilepay.data-key=",
                "mobilepay.money-enabled=false",
                "mobilepay.new-orders-enabled=true",
                "mobilepay.require-verified-email=false",
                "mobilepay.mail-from=",
                "mobilepay.rabbit-enabled=false",
                "mobilepay.payonclick.url=https://payonclick.in",
                "mobilepay.payonclick.key-id=",
                "mobilepay.payonclick.signing-secret=",
                "mobilepay.payonclick.tpin=",
                "mobilepay.payonclick.webhook-secret=",
                "mobilepay.payonclick.requests-per-minute=45",
                "mobilepay.razorpay.url=https://api.razorpay.com",
                "mobilepay.razorpay.key-id=",
                "mobilepay.razorpay.key-secret=",
                "mobilepay.razorpay.webhook-secret=",
                "mobilepay.worker.enabled=true",
                "mobilepay.worker.concurrency=4",
                "mobilepay.cloudinary.name=",
                "mobilepay.cloudinary.key=",
                "mobilepay.cloudinary.secret=",
                "mobilepay.risk.daily-order-limit=40",
                "mobilepay.risk.daily-amount-limit-minor=20000000",
                "mobilepay.cors.allowed-origins="
        ).run(context -> {
            assertNull(context.getStartupFailure());
            var props = context.getBean(MobilePayProperties.class);
            assertTrue(props.cors().allowedOrigins().isEmpty());
        });
    }

    @Test
    void bindsAndTrimsConfiguredCorsOrigins() {
        runner.withPropertyValues(
                "mobilepay.data-key=" + Base64.getEncoder().encodeToString(new byte[32]),
                "mobilepay.money-enabled=false",
                "mobilepay.new-orders-enabled=true",
                "mobilepay.require-verified-email=true",
                "mobilepay.mail-from=no-reply@pginfo.business",
                "mobilepay.rabbit-enabled=true",
                "mobilepay.payonclick.url=https://payonclick.in",
                "mobilepay.payonclick.key-id=",
                "mobilepay.payonclick.signing-secret=",
                "mobilepay.payonclick.tpin=",
                "mobilepay.payonclick.webhook-secret=",
                "mobilepay.payonclick.requests-per-minute=45",
                "mobilepay.razorpay.url=https://api.razorpay.com",
                "mobilepay.razorpay.key-id=",
                "mobilepay.razorpay.key-secret=",
                "mobilepay.razorpay.webhook-secret=",
                "mobilepay.worker.enabled=false",
                "mobilepay.worker.concurrency=4",
                "mobilepay.cloudinary.name=",
                "mobilepay.cloudinary.key=",
                "mobilepay.cloudinary.secret=",
                "mobilepay.risk.daily-order-limit=40",
                "mobilepay.risk.daily-amount-limit-minor=20000000",
                "mobilepay.cors.allowed-origins= https://pginfo.business , https://admin.pginfo.business "
        ).run(context -> {
            assertNull(context.getStartupFailure());
            var props = context.getBean(MobilePayProperties.class);
            assertEquals(List.of("https://pginfo.business", "https://admin.pginfo.business"),
                    props.cors().allowedOrigins());
            assertEquals(URI.create("https://payonclick.in"), props.payonclick().url());
        });
    }

    @Test
    void localPasswordAuthCannotBeEnabledInStagingOrProduction() {
        for (String profile : List.of("prod", "staging")) {
            new ApplicationContextRunner()
                    .withInitializer(context -> context.getEnvironment().setActiveProfiles("local", profile))
                    .withUserConfiguration(LocalStaffPasswords.class)
                    .withPropertyValues("mobilepay.admin.local-password.enabled=true")
                    .run(context -> {
                        assertNull(context.getStartupFailure());
                        assertTrue(context.getBeansOfType(LocalStaffPasswords.class).isEmpty());
                    });
        }
    }

    @Configuration
    @EnableConfigurationProperties(MobilePayProperties.class)
    static class PropertiesConfig {}
}
