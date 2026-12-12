package vn.edu.sales.domain.exception;

public class QueueBackpressureException extends RuntimeException {
    private final int retryAfterSeconds;

    public QueueBackpressureException(String message, int retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
