package hu.due.rewear.i18n;

import java.io.IOException;
import java.util.Objects;

/**
 * Exception carrying a translation key from {@code translations.csv} and optional format arguments so
 * user-facing errors render in the active UI language instead of leaking raw English strings.
 * <p>
 * The static factory helpers preserve standard Java exception types ({@link IllegalArgumentException},
 * {@link IllegalStateException}, {@link SecurityException}, {@link IOException}) and an English fallback
 * message for logs and programmatic callers while tagging the failure with its translation key.
 */
public class UserFacingException extends RuntimeException implements LocalizedError {

    /** Format argument that resolves a nested translation key (for example an enum status label). */
    public record KeyArg(String key) {
        public KeyArg {
            Objects.requireNonNull(key, "key");
        }
    }

    private final String messageKey;
    private final Object[] messageArgs;

    public UserFacingException(String messageKey, Object... args) {
        this(messageKey, null, args);
    }

    public UserFacingException(String messageKey, Throwable cause, Object... args) {
        super(resolveFallback(messageKey, args), cause);
        this.messageKey = Objects.requireNonNull(messageKey, "messageKey");
        this.messageArgs = copyArgs(args);
    }

    public static UserFacingException of(String messageKey, Object... args) {
        return new UserFacingException(messageKey, args);
    }

    public static KeyArg key(String nestedKey) {
        return new KeyArg(nestedKey);
    }

    public static IllegalArgumentException invalidInput(String messageKey, String fallbackMessage, Object... args) {
        return new LocalizedIllegalArgumentException(messageKey, fallbackMessage, null, args);
    }

    public static IllegalArgumentException invalidInput(String messageKey, String fallbackMessage,
                                                        Throwable cause, Object... args) {
        return new LocalizedIllegalArgumentException(messageKey, fallbackMessage, cause, args);
    }

    public static IllegalStateException invalidState(String messageKey, String fallbackMessage, Object... args) {
        return new LocalizedIllegalStateException(messageKey, fallbackMessage, null, args);
    }

    public static IllegalStateException invalidState(String messageKey, String fallbackMessage,
                                                     Throwable cause, Object... args) {
        return new LocalizedIllegalStateException(messageKey, fallbackMessage, cause, args);
    }

    public static SecurityException accessDenied(String messageKey, String fallbackMessage, Object... args) {
        return new LocalizedSecurityException(messageKey, fallbackMessage, args);
    }

    public static IOException io(String messageKey, String fallbackMessage, Object... args) {
        return new LocalizedIOException(messageKey, fallbackMessage, null, args);
    }

    public static IOException io(String messageKey, String fallbackMessage, Throwable cause, Object... args) {
        return new LocalizedIOException(messageKey, fallbackMessage, cause, args);
    }

    @Override
    public String messageKey() {
        return messageKey;
    }

    @Override
    public Object[] messageArgs() {
        return messageArgs.clone();
    }

    private static Object[] copyArgs(Object... args) {
        return args == null || args.length == 0 ? new Object[0] : args.clone();
    }

    private static String resolveFallback(String key, Object... args) {
        Objects.requireNonNull(key, "messageKey");
        I18nManager i18n = I18nManager.getInstance();
        Object[] copy = copyArgs(args);
        if (copy.length == 0) {
            return i18n.t(key);
        }
        Object[] resolved = new Object[copy.length];
        for (int i = 0; i < copy.length; i++) {
            resolved[i] = copy[i] instanceof KeyArg ka ? i18n.t(ka.key()) : copy[i];
        }
        return i18n.t(key, resolved);
    }

    private static final class LocalizedIllegalArgumentException extends IllegalArgumentException
            implements LocalizedError {
        private final String messageKey;
        private final Object[] messageArgs;

        LocalizedIllegalArgumentException(String messageKey, String fallbackMessage,
                                          Throwable cause, Object... args) {
            super(fallbackMessage, cause);
            this.messageKey = Objects.requireNonNull(messageKey, "messageKey");
            this.messageArgs = copyArgs(args);
        }

        @Override
        public String messageKey() {
            return messageKey;
        }

        @Override
        public Object[] messageArgs() {
            return messageArgs.clone();
        }
    }

    private static final class LocalizedIllegalStateException extends IllegalStateException
            implements LocalizedError {
        private final String messageKey;
        private final Object[] messageArgs;

        LocalizedIllegalStateException(String messageKey, String fallbackMessage,
                                       Throwable cause, Object... args) {
            super(fallbackMessage, cause);
            this.messageKey = Objects.requireNonNull(messageKey, "messageKey");
            this.messageArgs = copyArgs(args);
        }

        @Override
        public String messageKey() {
            return messageKey;
        }

        @Override
        public Object[] messageArgs() {
            return messageArgs.clone();
        }
    }

    private static final class LocalizedSecurityException extends SecurityException implements LocalizedError {
        private final String messageKey;
        private final Object[] messageArgs;

        LocalizedSecurityException(String messageKey, String fallbackMessage, Object... args) {
            super(fallbackMessage);
            this.messageKey = Objects.requireNonNull(messageKey, "messageKey");
            this.messageArgs = copyArgs(args);
        }

        @Override
        public String messageKey() {
            return messageKey;
        }

        @Override
        public Object[] messageArgs() {
            return messageArgs.clone();
        }
    }

    private static final class LocalizedIOException extends IOException implements LocalizedError {
        private final String messageKey;
        private final Object[] messageArgs;

        LocalizedIOException(String messageKey, String fallbackMessage, Throwable cause, Object... args) {
            super(fallbackMessage, cause);
            this.messageKey = Objects.requireNonNull(messageKey, "messageKey");
            this.messageArgs = copyArgs(args);
        }

        @Override
        public String messageKey() {
            return messageKey;
        }

        @Override
        public Object[] messageArgs() {
            return messageArgs.clone();
        }
    }
}
