package com.worknai.mobilepay.modules.admin.api;

import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.admin.application.LocalStaffPasswords;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("local & !staging & !prod")
@ConditionalOnProperty(prefix = "mobilepay.admin.local-password", name = "enabled", havingValue = "true")
@RequestMapping("/api/v1/admin/auth")
class LocalStaffAuthController {
    private final LocalStaffPasswords auth;
    private final RateLimits limits;

    LocalStaffAuthController(LocalStaffPasswords auth, RateLimits limits) {
        this.auth = auth;
        this.limits = limits;
    }

    @PostMapping("/login")
    @SecurityRequirements
    LocalStaffPasswords.Access login(@Valid @RequestBody Login input, HttpServletRequest request) {
        String email = Inputs.email(input.email());
        limits.count("staff-login-ip", request.getRemoteAddr(), 20, 60_000);
        limits.count("staff-login-email", email, 5, 60_000);
        return auth.login(email, input.password());
    }

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@AuthenticationPrincipal StaffPrincipal actor, @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer) {
        auth.logout(actor.id(), bearer.substring(7));
    }

    record Login(@NotBlank @Email @Size(max = 254) String email,
                 @Schema(format = "password") @NotBlank @Size(max = 128) String password) {}
}
