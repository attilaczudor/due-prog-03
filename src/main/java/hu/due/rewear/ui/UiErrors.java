package hu.due.rewear.ui;

import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.JOptionPane;
import java.awt.Component;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Single point for turning exceptions into localized UI messages.
 * <p>
 * {@link LocalizedError} failures render their translation key from {@code translations.csv}.
 * Any unlocalized exception is logged in full and presented with a generic localized fallback so raw English
 * or Java/SQLite internals never reach the user.
 */
public final class UiErrors {

    private static final Logger LOG = LoggerFactory.getLogger(UiErrors.class);

    private UiErrors() {
    }

    /** Formats {@code error} in the active language, logging unexpected failures. */
    public static String format(Throwable error, I18nManager i18n) {
        return format(error, i18n, null);
    }

    /**
     * Formats {@code error} in the active language, using {@code fallbackKey} instead of
     * {@code common.unexpected_error} when {@code error} is not a localized user-facing failure.
     */
    public static String format(Throwable error, I18nManager i18n, String fallbackKey) {
        Objects.requireNonNull(i18n, "i18n");
        if (error == null) {
            return i18n.t(fallbackKey != null ? fallbackKey : "common.unexpected_error");
        }
        Throwable unwrapped = unwrap(error);
        LocalizedError localized = findLocalized(unwrapped);
        if (localized != null) {
            return localized.format(i18n);
        }
        if (unwrapped instanceof SecurityException) {
            LOG.warn("Access denied in UI action: {}", unwrapped.getMessage(), unwrapped);
            return i18n.t(fallbackKey != null ? fallbackKey : "error.access_denied");
        }
        LOG.warn("Unexpected error in UI action", error);
        return i18n.t(fallbackKey != null ? fallbackKey : "common.unexpected_error");
    }

    /**
     * The message {@link #format(Throwable, I18nManager)} would give, without logging: for a caller that has
     * logged the failure itself, such as {@link UncaughtErrorHandler}.
     */
    static String describe(Throwable error, I18nManager i18n) {
        Objects.requireNonNull(i18n, "i18n");
        if (error == null) {
            return i18n.t("common.unexpected_error");
        }
        Throwable unwrapped = unwrap(error);
        LocalizedError localized = findLocalized(unwrapped);
        if (localized != null) {
            return localized.format(i18n);
        }
        return i18n.t(unwrapped instanceof SecurityException ? "error.access_denied" : "common.unexpected_error");
    }

    /** Formats an inline warning banner prefixed with the localized warning label. */
    public static String warning(Throwable error, I18nManager i18n) {
        return i18n.t("common.warning") + " — " + format(error, i18n);
    }

    /** Displays a localized error dialog for {@code error}. */
    public static void show(Component parent, Throwable error, I18nManager i18n) {
        show(parent, error, i18n, null);
    }

    /** Displays a localized error dialog for {@code error}, using {@code fallbackKey} for unexpected errors. */
    public static void show(Component parent, Throwable error, I18nManager i18n, String fallbackKey) {
        JOptionPane.showMessageDialog(parent, format(error, i18n, fallbackKey),
                i18n.t("common.error"), JOptionPane.ERROR_MESSAGE);
    }

    /** Returns {@code true} when any cause in {@code error} reports a SQLite UNIQUE constraint violation. */
    public static boolean isUniqueConstraint(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 8) {
            String message = current.getMessage();
            if (message != null && message.contains("UNIQUE")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (depth++ < 8 && current.getCause() != null
                && (current instanceof ExecutionException
                || current instanceof CompletionException
                || current instanceof UncheckedIOException)) {
            current = current.getCause();
        }
        return current;
    }

    private static LocalizedError findLocalized(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 4) {
            if (current instanceof LocalizedError localized) {
                return localized;
            }
            current = current.getCause();
        }
        return null;
    }
}
