package hu.due.rewear.nav;

/**
 * A call to the tax authority did not succeed.
 *
 * <p>{@link #retryable()} identifies conditions that may clear, such as a timeout or temporary outage.
 * The queue can retry those failures during preparation. Once an invoice request may have reached NAV,
 * its outcome needs to be established before another submission.
 */
public class NavException extends RuntimeException {
    private final boolean retryable;
    private final String errorCode;

    public NavException(String message, boolean retryable, String errorCode, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
        this.errorCode = errorCode;
    }

    public NavException(String message, boolean retryable) {
        this(message, retryable, null, null);
    }

    public boolean retryable() {
        return retryable;
    }

    /** NAV's own error code when it gave one, otherwise null. */
    public String errorCode() {
        return errorCode;
    }
}
