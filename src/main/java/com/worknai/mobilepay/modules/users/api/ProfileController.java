package com.worknai.mobilepay.modules.users.api;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.identity.application.IdentityService;
import com.worknai.mobilepay.modules.users.persistence.Profiles;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ProfileController {
    private final Profiles profiles;
    private final IdentityService identity;

    ProfileController(Profiles profiles, IdentityService identity) {
        this.profiles = profiles;
        this.identity = identity;
    }

    @GetMapping("/api/v1/me")
    Profile view(@AuthenticationPrincipal CustomerPrincipal customer) {
        var profile = profiles.findById(customer.id()).orElseThrow(ApiException::missing);
        return new Profile(profile.id(), profile.email(), profile.displayName(), profile.role(), profile.emailVerified(), profile.phone());
    }

    @PatchMapping("/api/v1/me")
    Profile update(@AuthenticationPrincipal CustomerPrincipal customer, @RequestBody @Valid UpdateProfile input) {
        identity.updateDisplayName(customer.id(), input.displayName());
        return view(customer);
    }

    record Profile(UUID id, String email, String displayName, String role, boolean emailVerified, String phone) {}

    record UpdateProfile(@NotBlank @Size(min = 2, max = 80) String displayName) {}
}
