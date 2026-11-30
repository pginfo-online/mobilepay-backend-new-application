package com.worknai.mobilepay.modules.admin.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.admin.persistence.AdminComplaints;
import com.worknai.mobilepay.modules.admin.persistence.AdminComplaints.Status;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ComplaintReview {
    private final AdminComplaints complaints;
    private final AuditLog audit;

    ComplaintReview(AdminComplaints complaints, AuditLog audit) {
        this.complaints = complaints;
        this.audit = audit;
    }

    @Transactional
    public AdminComplaints.Complaint change(UUID actor, UUID id, Status status, long revision, String reason) {
        complaints.lock(id);
        var current = complaints.find(id);
        AdminAccess.requireRevision(current.revision(), revision);
        if (current.reviewStatus() == status) {
            return current;
        }
        if (status == Status.OPEN || current.reviewStatus() == Status.CLOSED && status != Status.IN_REVIEW) {
            throw ApiException.conflict("INVALID_COMPLAINT_REVIEW_TRANSITION");
        }
        complaints.save(id, status);
        audit.recordStaff(actor, id, "BILL_COMPLAINT_REVIEW_" + status, reason);
        return complaints.find(id);
    }
}
