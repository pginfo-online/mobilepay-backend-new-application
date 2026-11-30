package com.worknai.mobilepay.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mobilepay.admin")
public record AdminProperties(boolean enabled, String issuer, String jwkSetUri, String audience, String requiredAcr) {}
