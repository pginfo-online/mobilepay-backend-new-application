package com.worknai.mobilepay.modules.users.api;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.users.persistence.Profiles;
import com.worknai.mobilepay.security.CustomerPrincipal;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ProfileController {
    private final Profiles profiles;

    ProfileController(Profiles profiles) {
        this.profiles = profiles;
    }

    @GetMapping("/api/v1/me")
    Profile view(@AuthenticationPrincipal CustomerPrincipal customer) {
        var profile = profiles.findById(customer.id()).orElseThrow(ApiException::missing);
        return new Profile(profile.id(), profile.email(), profile.displayName(), profile.role(), profile.emailVerified());
    }

    record Profile(UUID id, String email, String displayName, String role, boolean emailVerified) {}
}
