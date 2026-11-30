package com.worknai.mobilepay.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mobilepay.gifts")
public record GiftProperties(boolean enabled, int claimTtlHours, int reminderDelayHours) {
    public GiftProperties {
        if (claimTtlHours <= 0) {
            claimTtlHours = 72;
        }
        if (reminderDelayHours <= 0) {
            reminderDelayHours = 24;
        }
    }
}
