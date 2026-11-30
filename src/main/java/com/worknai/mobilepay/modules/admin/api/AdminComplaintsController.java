package com.worknai.mobilepay.modules.admin.api;

import com.worknai.mobilepay.modules.admin.application.ComplaintReview;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal;
import com.worknai.mobilepay.modules.admin.persistence.AdminComplaints;
import com.worknai.mobilepay.modules.admin.persistence.AdminPage;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import com.worknai.mobilepay.modules.disputes.application.BillComplaints;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/complaints")
class AdminComplaintsController {
    private final AdminComplaints complaints;
    private final BillComplaints providerComplaints;
    private final ComplaintReview reviews;
    private final AuditLog audit;

    AdminComplaintsController(AdminComplaints complaints, BillComplaints providerComplaints, ComplaintReview reviews, AuditLog audit) {
        this.complaints = complaints;
        this.providerComplaints = providerComplaints;
        this.reviews = reviews;
        this.audit = audit;
    }

    @GetMapping
    AdminPage<AdminComplaints.Complaint> complaints(@AuthenticationPrincipal StaffPrincipal actor,
                                                  @RequestParam(required = false) UUID paymentId,
                                                  @RequestParam(required = false) AdminComplaints.Status reviewStatus,
                                                  @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
                                                  @RequestParam(required = false) @Size(max = 128) String cursor) {
        var result = complaints.list(paymentId, reviewStatus, cursor, limit);
        audit.recordStaff(actor.id(), paymentId, "BILL_COMPLAINTS_VIEWED");
        return result;
    }

    @GetMapping("/{id}")
    AdminComplaints.Complaint complaint(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID id) {
        var result = complaints.find(id);
        audit.recordStaff(actor.id(), id, "BILL_COMPLAINT_VIEWED");
        return result;
    }

    @GetMapping("/{id}/provider-status")
    BillComplaints.Complaint providerStatus(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID id) {
        var complaint = complaints.find(id);
        audit.recordStaff(actor.id(), id, "BILL_COMPLAINT_PROVIDER_STATUS_ACCESSED");
        return providerComplaints.track(complaint.ownerId(), id);
    }

    @PutMapping("/{id}/review")
    AdminComplaints.Complaint review(@AuthenticationPrincipal StaffPrincipal actor, @PathVariable UUID id,
                                    @RequestBody @Valid Review request) {
        return reviews.change(actor.id(), id, request.status(), request.revision(), request.reasonCode());
    }

    record Review(@NotNull AdminComplaints.Status status, @NotNull @Min(0) Long revision,
                  @NotNull @Pattern(regexp = AdminDirectoryController.REASON_CODE) String reasonCode) {}
}
