package com.worknai.mobilepay.modules.providers.application;

import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import tools.jackson.databind.JsonNode;

public interface FulfillmentProvider {
    boolean canRecharge(ServiceKind kind, long amountMinor, int operator);
    JsonNode submit(ServiceKind kind, long amountMinor, String clientReference, JsonNode target);
    JsonNode byClientReference(ServiceKind kind, String clientReference);
    JsonNode byReference(ServiceKind kind, String reference);
    final class NotDebited extends ProviderFailure {
        public NotDebited(String code) {
            super(422, code, false);
        }
    }
}
