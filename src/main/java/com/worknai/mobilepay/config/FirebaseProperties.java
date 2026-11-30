package com.worknai.mobilepay.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mobilepay.firebase")
public record FirebaseProperties(boolean enabled, String projectId, String credentialsPath) {
    public FirebaseProperties {
        projectId = projectId == null ? "" : projectId.strip();
        credentialsPath = credentialsPath == null ? "" : credentialsPath.strip();
    }
}
