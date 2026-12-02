package com.worknai.mobilepay.modules.gifts.api;

import com.worknai.mobilepay.modules.gifts.application.GiftService;
import com.worknai.mobilepay.modules.gifts.domain.PublicGiftView;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/v1/public/gifts")
class PublicGiftController {
    private final GiftService gifts;

    PublicGiftController(GiftService gifts) {
        this.gifts = gifts;
    }

    @GetMapping("/{code}")
    ResponseEntity<PublicGiftView> preview(@PathVariable @Size(min = 6, max = 24) String code) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(gifts.publicPreview(code));
    }
}
