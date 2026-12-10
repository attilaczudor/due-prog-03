package hu.due.rewear.nav;

import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;

/**
 * A call to the tax authority did not succeed.
 *
 * <p>{@link #retryable()} identifies conditions that may clear, such as a timeout or temporary outage.
 * The queue can retry those failures during preparation. Once an invoice request may have reached NAV,
 * its outcome needs to be established before another submission.
 */
public class NavException extends RuntimeException implements LocalizedError {
    private final boolean retryable;
    private final String errorCode;
    private final String messageKey;
    private final Object[] messageArgs;

    public NavException(String message, boolean retryable, String errorCode, Throwable cause) {
        this(null, message, retryable, errorCode, cause);
    }

    public NavException(String message, boolean retryable) {
        this(null, message, retryable, null, null);
    }

    public static NavException localized(String messageKey, String fallbackMessage, boolean retryable, Object... args) {
        return new NavException(messageKey, fallbackMessage, retryable, null, null, args);
    }

    private NavException(String messageKey, String message, boolean retryable, String errorCode,
                         Throwable cause, Object... args) {
        super(message, cause);
        this.retryable = retryable;
        this.errorCode = errorCode;
        this.messageKey = messageKey;
        this.messageArgs = args == null || args.length == 0 ? new Object[0] : args.clone();
    }

    public boolean retryable() {
        return retryable;
    }

    /** NAV's own error code when it gave one, otherwise null. */
    public String errorCode() {
        return errorCode;
    }

    @Override
    public String messageKey() {
        return messageKey != null ? messageKey : "common.unexpected_error";
    }

    @Override
    public Object[] messageArgs() {
        return messageArgs.clone();
    }

    @Override
    public String format(I18nManager i18n) {
        return messageKey != null ? LocalizedError.super.format(i18n) : i18n.t("common.unexpected_error");
    }
}
