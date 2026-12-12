package vn.edu.sales.infrastructure.integration;

final class ProviderTransientException extends RuntimeException {
    private final int httpStatus;
    private final Integer retryAfterSeconds;
    private final boolean timedOutAfterSend;

    ProviderTransientException(
            int httpStatus,
            Integer retryAfterSeconds,
            boolean timedOutAfterSend,
            String message,
            Throwable cause
    ) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.retryAfterSeconds = retryAfterSeconds;
        this.timedOutAfterSend = timedOutAfterSend;
    }

    int httpStatus() {
        return httpStatus;
    }

    Integer retryAfterSeconds() {
        return retryAfterSeconds;
    }

    boolean timedOutAfterSend() {
        return timedOutAfterSend;
    }
}
