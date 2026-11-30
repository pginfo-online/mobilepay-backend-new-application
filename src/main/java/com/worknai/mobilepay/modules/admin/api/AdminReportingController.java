package com.worknai.mobilepay.modules.admin.api;

import com.worknai.mobilepay.modules.admin.application.StaffPrincipal;
import com.worknai.mobilepay.modules.admin.persistence.AdminReporting;
import com.worknai.mobilepay.modules.audit.application.AuditLog;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin")
class AdminReportingController {
    private final AdminReporting reports;
    private final AuditLog audit;

    AdminReportingController(AdminReporting reports, AuditLog audit) {
        this.reports = reports;
        this.audit = audit;
    }

    @GetMapping("/dashboard")
    AdminReporting.Dashboard dashboard(@AuthenticationPrincipal StaffPrincipal actor,
                                       @RequestParam(required = false) LocalDate from,
                                       @RequestParam(required = false) LocalDate to) {
        var report = reports.dashboard(from, to);
        audit.recordStaff(actor.id(), null, "DASHBOARD_VIEWED");
        return report;
    }

    @GetMapping("/reports/ledger")
    AdminReporting.LedgerReport ledger(@AuthenticationPrincipal StaffPrincipal actor,
                                      @RequestParam(required = false) LocalDate from,
                                      @RequestParam(required = false) LocalDate to) {
        var report = reports.ledger(from, to);
        audit.recordStaff(actor.id(), null, "LEDGER_REPORT_VIEWED");
        return report;
    }

    @GetMapping(value = "/reports/ledger.csv", produces = "text/csv")
    ResponseEntity<String> ledgerCsv(@AuthenticationPrincipal StaffPrincipal actor,
                                     @RequestParam(required = false) LocalDate from,
                                     @RequestParam(required = false) LocalDate to) {
        var report = reports.ledger(from, to);
        StringBuilder csv = new StringBuilder("date,event_type,entries,amount_minor,currency\r\n");
        for (var line : report.lines()) {
            String event = line.eventType().matches("[A-Z][A-Z0-9_]{0,31}") ? line.eventType() : "UNKNOWN";
            csv.append(line.date()).append(',').append(event).append(',').append(line.entries()).append(',')
                    .append(line.amountMinor().toPlainString()).append(',').append(report.currency()).append("\r\n");
        }
        audit.recordStaff(actor.id(), null, "LEDGER_REPORT_EXPORTED");
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=mobilepay-ledger.csv")
                .body(csv.toString());
    }

    @GetMapping("/audit")
    AdminReporting.AuditPage audit(@AuthenticationPrincipal StaffPrincipal actor,
                                  @RequestParam(required = false) UUID staffId,
                                  @RequestParam(required = false) UUID subjectId,
                                  @RequestParam(required = false) @Pattern(regexp = "[A-Z][A-Z0-9_]{0,63}") String action,
                                  @RequestParam(required = false) @Positive Long before,
                                  @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        var page = reports.audit(staffId, subjectId, action, before, limit);
        audit.recordStaff(actor.id(), subjectId, "AUDIT_LOG_VIEWED");
        return page;
    }
}
