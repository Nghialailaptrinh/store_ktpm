package vn.edu.sales.infrastructure.integration;

import com.fasterxml.jackson.databind.JsonNode;

final class ProviderClientException extends RuntimeException {
    private final int httpStatus;
    private final JsonNode errorPayload;

    ProviderClientException(int httpStatus, JsonNode errorPayload, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorPayload = errorPayload;
    }

    int httpStatus() {
        return httpStatus;
    }

    JsonNode errorPayload() {
        return errorPayload;
    }
}
