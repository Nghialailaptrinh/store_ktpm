package vn.edu.sales.domain.exception;

public class ExternalProviderUnavailableException extends RuntimeException {
    private final String providerName;
    private final String reasonCode;
    private final int retryAfterSeconds;

    public ExternalProviderUnavailableException(
            String providerName,
            String reasonCode,
            String message,
            int retryAfterSeconds
    ) {
        super(message);
        this.providerName = providerName;
        this.reasonCode = reasonCode;
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public ExternalProviderUnavailableException(
            String providerName,
            String reasonCode,
            String message,
            int retryAfterSeconds,
            Throwable cause
    ) {
        super(message, cause);
        this.providerName = providerName;
        this.reasonCode = reasonCode;
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public String getProviderName() {
        return providerName;
    }

    public String getReasonCode() {
        return reasonCode;
    }

    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
