package vn.edu.sales.domain.exception;

/**
 * Raised when a mutating payment request times out after transmission so the caller
 * transitions the payment record to {@code UNKNOWN} rather than {@code FAILED} or retrying with a new transaction.
 */
public class ExternalProviderTimeoutUnknownException extends RuntimeException {
    private final String providerName;

    public ExternalProviderTimeoutUnknownException(String providerName, String message, Throwable cause) {
        super(message, cause);
        this.providerName = providerName;
    }

    public String getProviderName() {
        return providerName;
    }
}
