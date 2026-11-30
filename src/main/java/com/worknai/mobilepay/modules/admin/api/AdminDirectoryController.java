package com.worknai.mobilepay.modules.admin.api;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.admin.application.AdminAccess;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal.Role;
import com.worknai.mobilepay.modules.admin.persistence.AdminDirectory;
import com.worknai.mobilepay.modules.admin.persistence.AdminPage;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin")
class AdminDirectoryController {
    static final String REASON_CODE = "[A-Z][A-Z0-9_]{2,63}";
    private final AdminDirectory directory;
    private final AdminAccess access;
    private final AuditLog audit;

    AdminDirectoryController(AdminDirectory directory, AdminAccess access, AuditLog audit) {
        this.directory = directory;
        this.access = access;
        this.audit = audit;
    }

    @GetMapping("/me")
    StaffPrincipal me(@AuthenticationPrincipal StaffPrincipal actor) {
        return actor;
    }

    @GetMapping("/staff")
    AdminPage<AdminDirectory.Staff> staff(@AuthenticationPrincipal StaffPrincipal actor,
                                          @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
                                          @RequestParam(required = false) @Size(max = 128) String cursor) {
        var result = access.staff(actor.id(), cursor, limit);
        audit.recordStaff(actor.id(), null, "STAFF_DIRECTORY_VIEWED");
        return result;
    }

    @PostMapping("/staff")
    @ResponseStatus(HttpStatus.CREATED)
    AdminDirectory.Staff add(@AuthenticationPrincipal StaffPrincipal actor, @RequestBody @Valid AddStaff request) {
        return access.addStaff(actor.id(), request.subject(), request.role(), request.reasonCode());
    }

    @PutMapping("/staff/{id}")
    AdminDirectory.Staff update(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID id,
                                @RequestBody @Valid ChangeStaff request) {
        return access.changeStaff(actor.id(), id, request.role(), request.enabled(), request.revision(), request.reasonCode());
    }

    @GetMapping("/customers")
    AdminPage<AdminDirectory.Customer> customers(@AuthenticationPrincipal StaffPrincipal actor,
                                                 @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
                                                 @RequestParam(required = false) @Size(max = 128) String cursor) {
        var result = directory.customers(cursor, limit);
        audit.recordStaff(actor.id(), null, "CUSTOMER_DIRECTORY_VIEWED");
        return result;
    }

    @PostMapping("/customers/search")
    AdminDirectory.Customer search(@AuthenticationPrincipal StaffPrincipal actor, @RequestBody @Valid Search request) {
        var result = directory.byEmail(Inputs.email(request.email()));
        audit.recordStaff(actor.id(), result.id(), "CUSTOMER_LOOKED_UP");
        return result;
    }

    @GetMapping("/customers/{id}")
    AdminDirectory.Customer customer(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID id) {
        var result = directory.customer(id);
        audit.recordStaff(actor.id(), id, "CUSTOMER_VIEWED");
        return result;
    }

    @PutMapping("/customers/{id}/order-restriction")
    AdminDirectory.Customer restriction(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID id,
                                       @RequestBody @Valid Restriction request) {
        return access.restrictCustomer(actor.id(), id, request.restricted(), request.revision(), request.reasonCode());
    }

    record Search(@NotBlank @Email @Size(max = 254) String email) {}
    record AddStaff(@NotBlank @Size(max = 255) @Pattern(regexp = "[^\\p{Cntrl}]+") String subject, @NotNull Role role,
                    @NotNull @Pattern(regexp = REASON_CODE) String reasonCode) {}
    record ChangeStaff(@NotNull Role role, @NotNull Boolean enabled, @NotNull @Min(0) Long revision,
                       @NotNull @Pattern(regexp = REASON_CODE) String reasonCode) {}
    record Restriction(@NotNull Boolean restricted, @NotNull @Min(0) Long revision,
                       @NotNull @Pattern(regexp = REASON_CODE) String reasonCode) {}
}
