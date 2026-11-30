package com.worknai.mobilepay.modules.admin.application;

import java.util.UUID;

public record StaffPrincipal(UUID id, Role role) {
    public enum Role { SECURITY_ADMIN, OPERATIONS, FINANCE, SUPPORT, AUDITOR }
}
