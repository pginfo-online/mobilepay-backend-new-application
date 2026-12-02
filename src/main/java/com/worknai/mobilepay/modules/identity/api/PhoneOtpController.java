package com.worknai.mobilepay.modules.identity.api;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.identity.application.IdentityService;
import com.worknai.mobilepay.modules.identity.application.PhoneOtp;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
class PhoneOtpController {
    private final PhoneOtp otp;
    private final RateLimits limits;

    PhoneOtpController(PhoneOtp otp, RateLimits limits) {
        this.otp = otp;
        this.limits = limits;
    }

    @PostMapping("/otp/request")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PhoneOtp.Challenge request(@Valid @RequestBody Number input, HttpServletRequest request) {
        return otp.request(input.canonical(), request.getRemoteAddr(), null);
    }

    @PostMapping("/otp/verify")
    IdentityService.Tokens verify(@Valid @RequestBody Login input, HttpServletRequest request) {
        limits.count("otp-verify-ip", request.getRemoteAddr(), 60, 60_000);
        return otp.login(input.challengeId(), input.code(), input.deviceName())
                .orElseThrow(() -> ApiException.invalid("OTP_INVALID_OR_EXPIRED"));
    }

    @PostMapping("/phone/request")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PhoneOtp.Challenge linkRequest(@Valid @RequestBody Number input, HttpServletRequest request,
                                   @AuthenticationPrincipal CustomerPrincipal user) {
        return otp.request(input.canonical(), request.getRemoteAddr(), user);
    }

    @PostMapping("/phone/verify")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void link(@Valid @RequestBody Confirmation input, HttpServletRequest request, @AuthenticationPrincipal CustomerPrincipal user) {
        limits.count("otp-verify-ip", request.getRemoteAddr(), 60, 60_000);
        if (!otp.link(input.challengeId(), input.code(), user)) throw ApiException.invalid("OTP_INVALID_OR_EXPIRED");
    }

    record Number(@NotNull @Pattern(regexp = "(?:[+]91)?[6-9][0-9]{9}") String phone,
                  @Pattern(regexp = "[A-Za-z0-9+/]{11}") String appHash) {
        String canonical() { return phone.length() == 10 ? "+91" + phone : phone; }
    }
    record Login(@NotNull UUID challengeId, @NotNull @Pattern(regexp = "[0-9]{4}(?:[0-9]{2})?") String code,
                 @NotBlank @Size(max = 80) String deviceName) {}
    record Confirmation(@NotNull UUID challengeId, @NotNull @Pattern(regexp = "[0-9]{4}(?:[0-9]{2})?") String code) {}
}
