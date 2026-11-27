package com.worknai.mobilepay.security;

import java.util.UUID;

public record CustomerPrincipal(UUID id, UUID sessionId, String role) {}
