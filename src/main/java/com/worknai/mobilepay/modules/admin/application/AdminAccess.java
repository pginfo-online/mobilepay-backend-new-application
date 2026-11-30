package com.worknai.mobilepay.modules.admin.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal.Role;
import com.worknai.mobilepay.modules.admin.persistence.AdminDirectory;
import com.worknai.mobilepay.modules.admin.persistence.AdminPage;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdminAccess {
    private final AdminDirectory directory;
    private final AuditLog audit;

    AdminAccess(AdminDirectory directory, AuditLog audit) {
        this.directory = directory;
        this.audit = audit;
    }

    public AdminPage<AdminDirectory.Staff> staff(UUID actor, String cursor, int limit) {
        return directory.staff(directory.staffIssuer(actor), cursor, limit);
    }

    @Transactional
    public AdminDirectory.Staff addStaff(UUID actor, String subject, Role role, String reason) {
        requireDelegable(role);
        String issuer = directory.staffIssuer(actor);
        if (LocalStaffPasswords.ISSUER.equals(issuer)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "LOCAL_STAFF_REQUIRES_SEED");
        }
        var row = directory.addStaff(issuer, subject, role);
        audit.recordStaff(actor, row.id(), "STAFF_ADDED_AS_" + role, reason);
        return row;
    }

    @Transactional
    public AdminDirectory.Staff changeStaff(UUID actor, UUID id, Role role, boolean enabled, long revision, String reason) {
        requireDelegable(role);
        var before = directory.lockedStaff(id, directory.staffIssuer(actor));
        requireDelegable(before.role());
        requireRevision(before.revision(), revision);
        if (before.role() == role && before.enabled() == enabled) {
            return before;
        }
        var updated = directory.changeStaff(id, role, enabled);
        if (before.role() != role) {
            audit.recordStaff(actor, id, "STAFF_ROLE_CHANGED_TO_" + role, reason);
        }
        if (before.enabled() != enabled) {
            audit.recordStaff(actor, id, enabled ? "STAFF_ENABLED" : "STAFF_DISABLED", reason);
        }
        return updated;
    }

    @Transactional
    public AdminDirectory.Customer restrictCustomer(UUID actor, UUID id, boolean restricted, long revision, String reason) {
        var before = directory.lockedCustomer(id);
        requireRevision(before.restrictionRevision(), revision);
        if (before.ordersRestricted() == restricted) {
            return before;
        }
        directory.restrictCustomer(id, restricted);
        audit.recordStaff(actor, id, restricted ? "CUSTOMER_ORDERS_RESTRICTED" : "CUSTOMER_ORDERS_UNRESTRICTED", reason);
        return directory.customer(id);
    }

    static void requireRevision(long current, long expected) {
        if (current != expected) {
            throw ApiException.conflict("ADMIN_REVISION_CONFLICT");
        }
    }

    private static void requireDelegable(Role role) {
        if (role == Role.SECURITY_ADMIN) {
            throw ApiException.invalid("SECURITY_ADMIN_MANAGED_OUTSIDE_API");
        }
    }
}
