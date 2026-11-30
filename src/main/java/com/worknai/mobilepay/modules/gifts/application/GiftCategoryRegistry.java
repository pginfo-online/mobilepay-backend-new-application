package com.worknai.mobilepay.modules.gifts.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.modules.gifts.domain.GiftCategoryHandler;
import com.worknai.mobilepay.modules.gifts.domain.GiftCategoryMeta;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
public class GiftCategoryRegistry {
    private static final List<GiftCategoryMeta> ROADMAP_CATEGORIES = List.of(
            new GiftCategoryMeta("DTH", "DTH Recharge", "Gift TV & entertainment packs", "tv", false, true, 2, 10_000, 5_000_000),
            new GiftCategoryMeta("BILL_PAY", "Utility Bills", "Pay electricity, water or broadband for loved ones", "bill", false, true, 3, 10_000, 5_000_000),
            new GiftCategoryMeta("VOUCHER", "Brand Vouchers", "Instant digital gift cards & celebration vouchers", "card", false, true, 4, 10_000, 5_000_000)
    );

    private final Map<String, GiftCategoryHandler> handlers;

    public GiftCategoryRegistry(List<GiftCategoryHandler> handlers) {
        this.handlers = handlers.stream()
                .collect(Collectors.toUnmodifiableMap(h -> h.categoryCode().toUpperCase(Locale.ROOT), Function.identity()));
    }

    public GiftCategoryHandler requireActive(String categoryCode) {
        if (categoryCode == null || categoryCode.isBlank()) {
            throw ApiException.invalid("GIFT_CATEGORY_REQUIRED");
        }
        GiftCategoryHandler handler = handlers.get(categoryCode.strip().toUpperCase(Locale.ROOT));
        if (handler == null || !handler.metadata().enabled()) {
            throw ApiException.invalid("GIFT_CATEGORY_UNSUPPORTED");
        }
        return handler;
    }

    public GiftCategoryMeta metadata(String categoryCode) {
        GiftCategoryHandler handler = handlers.get(categoryCode.strip().toUpperCase(Locale.ROOT));
        if (handler != null) {
            return handler.metadata();
        }
        return ROADMAP_CATEGORIES.stream()
                .filter(c -> c.code().equalsIgnoreCase(categoryCode))
                .findFirst()
                .orElse(new GiftCategoryMeta(categoryCode, categoryCode, "", "gift", false, false, 99, 100, 5_000_000));
    }

    public List<GiftCategoryMeta> listAll() {
        var result = new ArrayList<GiftCategoryMeta>();
        handlers.values().stream().map(GiftCategoryHandler::metadata).forEach(result::add);
        for (var roadmap : ROADMAP_CATEGORIES) {
            if (!handlers.containsKey(roadmap.code())) {
                result.add(roadmap);
            }
        }
        result.sort(Comparator.comparingInt(GiftCategoryMeta::sortOrder));
        return List.copyOf(result);
    }
}
