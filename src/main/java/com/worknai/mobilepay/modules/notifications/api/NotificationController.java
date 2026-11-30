package com.worknai.mobilepay.modules.notifications.api;

import com.worknai.mobilepay.modules.notifications.application.PaymentNotifications;
import com.worknai.mobilepay.security.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/notifications")
class NotificationController {
    private final PaymentNotifications notifications;

    NotificationController(PaymentNotifications notifications) {
        this.notifications = notifications;
    }

    @GetMapping
    PaymentNotifications.Inbox list(@AuthenticationPrincipal CustomerPrincipal customer,
                                    @RequestParam(required = false) @Min(1) Long beforeId,
                                    @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
        return notifications.inbox(customer.id(), beforeId, limit);
    }

    @GetMapping("/feed")
    PaymentNotifications.Feed feed(@AuthenticationPrincipal CustomerPrincipal customer,
                                   @RequestParam(required = false) Instant before,
                                   @RequestParam(defaultValue = "25") @Min(1) @Max(50) int limit) {
        return notifications.feed(customer.id(), before, limit);
    }

    @PostMapping("/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void markRead(@AuthenticationPrincipal CustomerPrincipal customer, @PathVariable @Min(1) long id) {
        notifications.markRead(customer.id(), id);
    }

    @PostMapping("/feed/{source}/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void markFeedRead(@AuthenticationPrincipal CustomerPrincipal customer,
                      @PathVariable @Pattern(regexp = "PAYMENT|APP") String source,
                      @PathVariable @Min(1) long id) {
        if ("APP".equals(source)) {
            notifications.markAppNotificationRead(customer.id(), id);
        } else {
            notifications.markRead(customer.id(), id);
        }
    }

    @PostMapping("/read-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void markAllRead(@AuthenticationPrincipal CustomerPrincipal customer) {
        notifications.markAllRead(customer.id());
    }

    @PutMapping("/device")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void register(@AuthenticationPrincipal CustomerPrincipal customer, @RequestBody @Valid Registration registration) {
        notifications.register(customer.id(), customer.sessionId(), registration.token(),
                registration.platform(), registration.deviceId(), registration.appVersion());
    }

    @DeleteMapping("/device")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unregister(@AuthenticationPrincipal CustomerPrincipal customer) {
        notifications.unregister(customer.sessionId());
    }

    record Registration(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9:_-]{20,1024}") String token,
            @Size(max = 16) String platform,
            @Size(max = 128) String deviceId,
            @Size(max = 32) String appVersion) {}
}
