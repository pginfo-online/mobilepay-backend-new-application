package com.worknai.mobilepay.modules.identity.api;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.identity.application.IdentityService;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
class IdentityController {
    private static final String TOKEN = "[A-Za-z0-9_-]{43}";
    private final IdentityService identity;
    private final RateLimits limits;

    IdentityController(IdentityService identity, RateLimits limits) {
        this.identity = identity;
        this.limits = limits;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void register(@Valid @RequestBody Register input, HttpServletRequest request) {
        String email = throttle("register", input.email(), request, 5);
        identity.register(email, input.password(), input.displayName());
    }

    @PostMapping("/login")
    IdentityService.Tokens login(@Valid @RequestBody Login input, HttpServletRequest request) {
        return identity.login(throttle("login", input.email(), request, 10), input.password(), input.deviceName());
    }

    @PostMapping("/refresh")
    IdentityService.Tokens refresh(@Valid @RequestBody Token token, HttpServletRequest request) {
        limits.count("refresh-ip", request.getRemoteAddr(), 60, 60_000);
        return identity.refresh(token.token()).orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN"));
    }

    @PostMapping("/recovery")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void recover(@Valid @RequestBody Recovery input, HttpServletRequest request) {
        identity.requestRecovery(throttle("recovery", input.email(), request, 3));
    }

    @PostMapping("/recovery/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void reset(@Valid @RequestBody Reset input, HttpServletRequest request) {
        limits.count("reset-ip", request.getRemoteAddr(), 12, 60_000);
        identity.resetPassword(input.token(), input.password());
    }

    @PostMapping("/email-verification")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void requestVerification(@AuthenticationPrincipal CustomerPrincipal user, @Valid @RequestBody(required = false) Recovery input) {
        limits.count("email-verification", user.id().toString(), 3, 60_000);
        if (input != null) limits.count("verification-email", Inputs.email(input.email()), 5, 3_600_000);
        identity.requestEmailVerification(user.id(), input == null ? null : Inputs.email(input.email()));
    }

    @PostMapping("/email-verification/confirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void confirmVerification(@AuthenticationPrincipal CustomerPrincipal user, @Valid @RequestBody Token input) {
        identity.confirmEmail(user.id(), input.token());
    }

    @GetMapping("/sessions")
    List<IdentityService.Session> sessions(@AuthenticationPrincipal CustomerPrincipal user) {
        return identity.sessions(user.id());
    }

    @DeleteMapping("/sessions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(@AuthenticationPrincipal CustomerPrincipal user, @PathVariable UUID id) {
        identity.revoke(user.id(), id, "SESSION_REVOKED");
    }

    private String throttle(String action, String email, HttpServletRequest request, int accountMaximum) {
        String normalized = Inputs.email(email);
        limits.count(action + "-ip", request.getRemoteAddr(), 30, 60_000);
        limits.count(action + "-account", normalized, accountMaximum, 60_000);
        return normalized;
    }

    record Register(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(min = 12, max = 128) String password,
                    @NotBlank @Size(max = 80) String displayName) {}
    record Login(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 128) String password,
                 @NotBlank @Size(max = 80) String deviceName) {}
    record Token(@NotBlank @Pattern(regexp = TOKEN) String token) {}
    record Recovery(@NotBlank @Email @Size(max = 254) String email) {}
    record Reset(@NotBlank @Pattern(regexp = TOKEN) String token, @NotBlank @Size(min = 12, max = 128) String password) {}
}
