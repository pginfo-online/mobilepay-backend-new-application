package com.worknai.mobilepay.modules.disputes.application;

import tools.jackson.databind.JsonNode;

public interface DisputeGateway {
    JsonNode disputes(int limit, int skip);
    JsonNode dispute(String disputeId);
}
