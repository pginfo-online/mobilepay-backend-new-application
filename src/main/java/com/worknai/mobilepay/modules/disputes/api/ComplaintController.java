package com.worknai.mobilepay.modules.disputes.api;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.disputes.application.BillComplaints;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/bbps/complaints")
class ComplaintController {
    private final BillComplaints complaints;

    ComplaintController(BillComplaints complaints) {
        this.complaints = complaints;
    }

    @PostMapping("/{paymentId}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    BillComplaints.Complaint raise(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable UUID paymentId,
                                  @RequestHeader("Idempotency-Key") @Pattern(regexp = Inputs.IDEMPOTENCY_KEY) String key,
                                  @RequestBody @Valid NewComplaint input) {
        return complaints.raise(customer.id(), paymentId, key, input.type(), input.description());
    }

    @GetMapping("/{id}")
    BillComplaints.Complaint track(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable UUID id) {
        return complaints.track(customer.id(), id);
    }

    record NewComplaint(@NotBlank @Pattern(regexp = "amount_not_adjusted|duplicate_payment|wrong_amount|wrong_account|service_not_received|service_disconnected")
                        String type, @NotBlank @Size(max = 255) String description) {}
}
