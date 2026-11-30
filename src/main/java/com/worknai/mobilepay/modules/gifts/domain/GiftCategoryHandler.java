package com.worknai.mobilepay.modules.gifts.domain;

import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import tools.jackson.databind.JsonNode;

public interface GiftCategoryHandler {
    GiftCategoryMeta metadata();

    default String categoryCode() {
        return metadata().code();
    }

    ValidatedGift validateAndBuild(JsonNode payload);

    ServiceKind fulfillmentServiceKind();

    default void onGiftFunded(GiftOrder gift, String personalMessage) {}

    default void onGiftClaimed(GiftOrder gift, String senderPhone) {}

    default void onGiftFulfilled(GiftOrder gift, Payment payment, String senderPhone) {}

    default void onGiftFailedOrRefunded(GiftOrder gift, Payment payment, String senderPhone, String reason) {}

    default void onGiftReminder(GiftOrder gift) {}

    record ValidatedGift(
            long amountMinor,
            JsonNode paymentTarget,
            JsonNode encryptedDetails,
            JsonNode publicSummary
    ) {}
}
