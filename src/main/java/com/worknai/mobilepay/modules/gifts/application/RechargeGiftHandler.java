package com.worknai.mobilepay.modules.gifts.application;

import static com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient.RECHARGE;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Inputs;
import com.worknai.mobilepay.modules.gifts.domain.GiftCategoryHandler;
import com.worknai.mobilepay.modules.gifts.domain.GiftCategoryMeta;
import com.worknai.mobilepay.modules.gifts.domain.GiftOrder;
import com.worknai.mobilepay.modules.notifications.application.PaymentNotifications;
import com.worknai.mobilepay.modules.payments.domain.Payment;
import com.worknai.mobilepay.modules.providers.application.ProviderCatalogue;
import com.worknai.mobilepay.modules.providers.application.ServiceKind;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class RechargeGiftHandler implements GiftCategoryHandler {
    private static final GiftCategoryMeta META = new GiftCategoryMeta(
            "RECHARGE",
            "Mobile Recharge",
            "Gift instant prepaid plans & talktime",
            "mobile",
            true,
            false,
            1,
            100,
            5_000_000
    );

    private final ProviderCatalogue catalogue;
    private final ObjectMapper mapper;
    private final MetaWhatsAppClient whatsapp;
    private final PaymentNotifications notifications;
    private final JdbcTemplate jdbc;

    public RechargeGiftHandler(ProviderCatalogue catalogue, ObjectMapper mapper, MetaWhatsAppClient whatsapp,
                               PaymentNotifications notifications, JdbcTemplate jdbc) {
        this.catalogue = catalogue;
        this.mapper = mapper;
        this.whatsapp = whatsapp;
        this.notifications = notifications;
        this.jdbc = jdbc;
    }

    @Override
    public GiftCategoryMeta metadata() {
        return META;
    }

    @Override
    public ServiceKind fulfillmentServiceKind() {
        return ServiceKind.PREPAID;
    }

    @Override
    public ValidatedGift validateAndBuild(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            throw ApiException.invalid("GIFT_PAYLOAD_REQUIRED");
        }
        int operatorId = payload.path("operatorId").asInt(-1);
        long amountMinor = payload.path("amountMinor").asLong(-1);
        if (operatorId <= 0) {
            throw ApiException.invalid("OPERATOR_REQUIRED");
        }
        if (amountMinor < META.minAmountMinor() || amountMinor > META.maxAmountMinor() || amountMinor % 100 != 0) {
            throw ApiException.invalid("RECHARGE_REQUIRES_WHOLE_RUPEES");
        }
        String localNumber = Inputs.accountNumber(payload.path("number").asString(""), true);

        String operatorName = resolveOperatorName(operatorId, payload.path("operatorName").asString(""));
        JsonNode quote = catalogue.live(RECHARGE + "/quote", Map.of("operator_id", operatorId, "amount", amountMinor / 100));
        if (!"PREPAID".equals(quote.path("service").asString()) || quote.path("operator_id").asInt(-1) != operatorId) {
            throw ApiException.invalid("INVALID_OPERATOR_FOR_SERVICE");
        }
        if (!quote.path("sufficient").asBoolean(false)) {
            throw ApiException.invalid("PLAN_UNAVAILABLE");
        }

        String circleCode = payload.path("circleCode").asString("");
        String planSummary = payload.path("planSummary").asString("").strip();
        if (planSummary.length() > 140) {
            planSummary = planSummary.substring(0, 140);
        }

        JsonNode paymentTarget = mapper.createObjectNode()
                .put("number", localNumber)
                .put("operator", operatorId)
                .put("category", "RECHARGE");

        var details = mapper.createObjectNode()
                .put("number", localNumber)
                .put("operatorId", operatorId)
                .put("operatorName", operatorName);
        if (!circleCode.isBlank()) {
            details.put("circleCode", circleCode.strip());
        }
        if (!planSummary.isBlank()) {
            details.put("planSummary", planSummary);
        }

        var summary = mapper.createObjectNode()
                .put("categoryLabel", META.displayName())
                .put("operatorId", operatorId)
                .put("operatorName", operatorName);
        if (!planSummary.isBlank()) {
            summary.put("planSummary", planSummary);
        }

        return new ValidatedGift(amountMinor, paymentTarget, details, summary);
    }

    private String resolveOperatorName(int operatorId, String fallbackName) {
        JsonNode operatorsNode = catalogue.cached(RECHARGE + "/operators", Map.of("service", "PREPAID"), Duration.ofMinutes(10))
                .path("operators");
        if (operatorsNode.isArray()) {
            for (JsonNode op : operatorsNode) {
                if (op.path("operator_id").asInt(-1) == operatorId) {
                    if (!op.path("is_available").asBoolean(true)) {
                        throw ApiException.invalid("OPERATOR_UNAVAILABLE");
                    }
                    String name = op.path("name").asString("").strip();
                    if (!name.isEmpty()) {
                        return name;
                    }
                }
            }
            throw ApiException.invalid("INVALID_OPERATOR_FOR_SERVICE");
        }
        String clean = fallbackName == null ? "" : fallbackName.strip();
        return clean.isEmpty() ? "Operator #" + operatorId : clean;
    }

    @Override
    public void onGiftFunded(GiftOrder gift, String personalMessage) {
        String amountRupees = Inputs.rupees(gift.amountMinor()).stripTrailingZeros().toPlainString();
        String messageText = (personalMessage == null || personalMessage.isBlank())
                ? "Enjoy your mobile recharge gift!"
                : personalMessage.strip();

        whatsapp.enqueueTemplate(
                gift.id(),
                gift.recipientPhone(),
                "gift_recharge_invitation",
                List.of(gift.recipientName(), amountRupees, messageText),
                List.of(gift.giftCode())
        );

        notifications.notifyUser(
                gift.senderId(),
                "GIFT",
                "GIFT_READY",
                "gift_updates",
                "Gift ready to share!",
                "Your ₹" + amountRupees + " recharge gift for " + gift.recipientName() + " is ready. Share it via WhatsApp or SMS.",
                "mobilepay://gift/" + gift.giftCode(),
                gift.id(),
                gift.giftCode(),
                Map.of("role", "SENDER", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
        );

        findUserIdByPhone(gift.recipientPhone()).ifPresent(recipientId ->
                notifications.notifyUser(
                        recipientId,
                        "GIFT",
                        "GIFT_RECEIVED",
                        "gift_updates",
                        "You received a ₹" + amountRupees + " gift!",
                        gift.senderName() + " sent you a mobile recharge gift. Tap to reveal and claim it.",
                        "https://mobilepay.cafe/gift/" + gift.giftCode(),
                        gift.id(),
                        gift.giftCode(),
                        Map.of("role", "RECIPIENT", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
                ));
    }

    @Override
    public void onGiftReminder(GiftOrder gift) {
        String amountRupees = Inputs.rupees(gift.amountMinor()).stripTrailingZeros().toPlainString();
        whatsapp.enqueueTemplate(
                gift.id(),
                gift.recipientPhone(),
                "gift_recharge_claim_reminder",
                List.of(gift.recipientName(), amountRupees),
                List.of(gift.giftCode())
        );
        findUserIdByPhone(gift.recipientPhone()).ifPresent(recipientId ->
                notifications.notifyUser(
                        recipientId,
                        "GIFT",
                        "GIFT_REMINDER",
                        "gift_updates",
                        "Your ₹" + amountRupees + " gift is waiting!",
                        gift.senderName() + "'s mobile recharge gift hasn't been claimed yet. Tap to reveal & claim.",
                        "https://mobilepay.cafe/gift/" + gift.giftCode(),
                        gift.id(),
                        gift.giftCode(),
                        Map.of("role", "RECIPIENT", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
                ));
    }

    @Override
    public void onGiftClaimed(GiftOrder gift, String senderPhone) {
        String amountRupees = Inputs.rupees(gift.amountMinor()).stripTrailingZeros().toPlainString();
        if (senderPhone != null && !senderPhone.isBlank()) {
            whatsapp.enqueueTemplate(
                    gift.id(),
                    senderPhone,
                    "gift_recharge_claimed",
                    List.of(gift.senderName(), amountRupees, gift.recipientName()),
                    List.of()
            );
        }
        notifications.notifyUser(
                gift.senderId(),
                "GIFT",
                "GIFT_CLAIMED",
                "gift_updates",
                gift.recipientName() + " claimed your gift!",
                "Your ₹" + amountRupees + " recharge gift has been claimed and is now processing.",
                "mobilepay://gift/" + gift.giftCode(),
                gift.id(),
                gift.giftCode(),
                Map.of("role", "SENDER", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
        );
    }

    @Override
    public void onGiftFulfilled(GiftOrder gift, Payment payment, String senderPhone) {
        String amountRupees = Inputs.rupees(gift.amountMinor()).stripTrailingZeros().toPlainString();
        String localPhone = Inputs.localIndianPhone(gift.recipientPhone());
        String operatorName = summaryField(gift, "operatorName", "Mobile Operator");

        whatsapp.enqueueTemplate(
                gift.id(),
                gift.recipientPhone(),
                "gift_recharge_success",
                List.of(gift.recipientName(), amountRupees, localPhone, operatorName),
                List.of()
        );

        UUID recipientUser = gift.claimedBy() != null ? gift.claimedBy() : findUserIdByPhone(gift.recipientPhone()).orElse(null);
        if (recipientUser != null) {
            notifications.notifyUser(
                    recipientUser,
                    "GIFT",
                    "GIFT_RECHARGE_SUCCESS",
                    "gift_updates",
                    "Gift recharge successful!",
                    "Your ₹" + amountRupees + " " + operatorName + " recharge for " + localPhone + " is complete.",
                    "mobilepay://gift/" + gift.giftCode(),
                    gift.id(),
                    gift.giftCode(),
                    Map.of("role", "RECIPIENT", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
            );
        }

        notifications.notifyUser(
                gift.senderId(),
                "GIFT",
                "GIFT_DELIVERED",
                "gift_updates",
                "Gift delivered to " + gift.recipientName() + "!",
                "The ₹" + amountRupees + " " + operatorName + " recharge gift for " + gift.recipientName() + " succeeded.",
                "mobilepay://gift/" + gift.giftCode(),
                gift.id(),
                gift.giftCode(),
                Map.of("role", "SENDER", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
        );
    }

    @Override
    public void onGiftFailedOrRefunded(GiftOrder gift, Payment payment, String senderPhone, String reason) {
        String amountRupees = Inputs.rupees(gift.amountMinor()).stripTrailingZeros().toPlainString();
        String localPhone = Inputs.localIndianPhone(gift.recipientPhone());

        if ("FAILED_INIT".equals(reason)) {
            if (senderPhone != null && !senderPhone.isBlank()) {
                whatsapp.enqueueTemplate(
                        gift.id(),
                        senderPhone,
                        "gift_recharge_failed",
                        List.of(gift.senderName(), amountRupees, localPhone, gift.giftCode()),
                        List.of()
                );
            }
            notifications.notifyUser(
                    gift.senderId(),
                    "GIFT",
                    "GIFT_RECHARGE_FAILED",
                    "gift_updates",
                    "Gift recharge could not be completed",
                    "Your ₹" + amountRupees + " gift for " + gift.recipientName() + " (" + gift.giftCode() + ") failed. A refund is being processed.",
                    "mobilepay://gift/" + gift.giftCode(),
                    gift.id(),
                    gift.giftCode(),
                    Map.of("role", "SENDER", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
            );
            if (gift.claimedBy() != null) {
                notifications.notifyUser(
                        gift.claimedBy(),
                        "GIFT",
                        "GIFT_RECHARGE_FAILED",
                        "gift_updates",
                        "Gift recharge update",
                        "The ₹" + amountRupees + " recharge gift (" + gift.giftCode() + ") could not be completed by the operator. The sender will be refunded.",
                        "mobilepay://gift/" + gift.giftCode(),
                        gift.id(),
                        gift.giftCode(),
                        Map.of("role", "RECIPIENT", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
                );
            }
        } else if ("REFUNDED".equals(reason)) {
            notifications.notifyUser(
                    gift.senderId(),
                    "GIFT",
                    "GIFT_REFUNDED",
                    "gift_updates",
                    "Gift refund completed",
                    "₹" + amountRupees + " for gift " + gift.giftCode() + " has been refunded to your payment method.",
                    "mobilepay://gift/" + gift.giftCode(),
                    gift.id(),
                    gift.giftCode(),
                    Map.of("role", "SENDER", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
            );
        } else if ("EXPIRED".equals(reason)) {
            notifications.notifyUser(
                    gift.senderId(),
                    "GIFT",
                    "GIFT_EXPIRED",
                    "gift_updates",
                    "Unclaimed gift expired",
                    "Your ₹" + amountRupees + " gift for " + gift.recipientName() + " expired unclaimed. A refund has been initiated.",
                    "mobilepay://gift/" + gift.giftCode(),
                    gift.id(),
                    gift.giftCode(),
                    Map.of("role", "SENDER", "amountMinor", gift.amountMinor(), "giftCode", gift.giftCode())
            );
        }
    }

    private Optional<UUID> findUserIdByPhone(String phoneE164) {
        return jdbc.queryForList("SELECT id FROM customer_account WHERE phone = ?", UUID.class, phoneE164)
                .stream().findFirst();
    }

    private String summaryField(GiftOrder gift, String field, String fallback) {
        try {
            JsonNode node = mapper.readTree(gift.summaryJson());
            String val = node.path(field).asString("").strip();
            return val.isEmpty() ? fallback : val;
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
