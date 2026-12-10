package hu.due.rewear.i18n;

import java.util.Objects;

/**
 * Implemented by exceptions whose user-facing text comes from a {@code translations.csv} key rather than a
 * raw English string.
 */
public interface LocalizedError {

    String messageKey();

    Object[] messageArgs();

    default String format(I18nManager i18n) {
        Objects.requireNonNull(i18n, "i18n");
        Object[] raw = messageArgs();
        if (raw == null || raw.length == 0) {
            return i18n.t(messageKey());
        }
        Object[] resolved = new Object[raw.length];
        for (int i = 0; i < raw.length; i++) {
            resolved[i] = raw[i] instanceof UserFacingException.KeyArg ka ? i18n.t(ka.key()) : raw[i];
        }
        return i18n.t(messageKey(), resolved);
    }
}
