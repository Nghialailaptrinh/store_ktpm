package vn.edu.sales.domain.exception;

/**
 * Thrown when a background job worker loses leased execution ownership (stale fencing claim token)
 * so it aborts in-flight database or object-storage mutations without overwriting the active owner.
 */
public class LostJobOwnershipException extends RuntimeException {
    public LostJobOwnershipException(String message) {
        super(message);
    }
}
