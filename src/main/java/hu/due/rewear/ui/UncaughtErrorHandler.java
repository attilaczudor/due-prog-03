package hu.due.rewear.ui;

import hu.due.rewear.i18n.I18nManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The last stop for an exception nothing else caught: a listener, a renderer, a background thread.
 *
 * <p>Without it such an exception goes to standard error, and the packaged application has no console, so it
 * was neither in the log file nor shown to anybody. This handler writes it to the log with its thread and shows
 * the same message {@link UiErrors} would: the translated text of a user-facing failure, otherwise the generic
 * "Unexpected error".
 *
 * <p>A failure in painting comes back on every repaint, and a dialog causes a repaint. So one dialog is shown at
 * a time, and a failure already shown once (same type and first stack frame) is only logged when it recurs.
 */
public final class UncaughtErrorHandler implements Thread.UncaughtExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(UncaughtErrorHandler.class);

    private final I18nManager i18n;
    private final Consumer<String> presenter;
    private final AtomicBoolean showing = new AtomicBoolean(false);
    private final Set<String> shown = ConcurrentHashMap.newKeySet();

    /** A handler that shows its message through {@code presenter}, called on the event dispatch thread. */
    UncaughtErrorHandler(I18nManager i18n, Consumer<String> presenter) {
        this.i18n = Objects.requireNonNull(i18n, "i18n");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
    }

    /** Installs the handler for every thread, the event dispatch thread included, showing an error dialog. */
    public static UncaughtErrorHandler install(I18nManager i18n) {
        UncaughtErrorHandler handler = new UncaughtErrorHandler(i18n, message -> {
            if (!GraphicsEnvironment.isHeadless()) {
                JOptionPane.showMessageDialog(null, message, i18n.t("common.error"), JOptionPane.ERROR_MESSAGE);
            }
        });
        Thread.setDefaultUncaughtExceptionHandler(handler);
        return handler;
    }

    @Override
    public void uncaughtException(Thread thread, Throwable error) {
        LOG.error("Uncaught exception on thread {}", thread == null ? "?" : thread.getName(), error);
        if (error == null || !shown.add(signature(error))) {
            return;
        }
        String message;
        try {
            message = UiErrors.describe(error, i18n);
        } catch (RuntimeException formatting) {
            LOG.warn("Could not translate an uncaught exception", formatting);
            return;
        }
        Runnable present = () -> {
            if (!showing.compareAndSet(false, true)) {
                return;
            }
            try {
                presenter.accept(message);
            } catch (RuntimeException presenting) {
                LOG.warn("Could not show an uncaught exception", presenting);
            } finally {
                showing.set(false);
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            present.run();
        } else {
            SwingUtilities.invokeLater(present);
        }
    }

    private static String signature(Throwable error) {
        StackTraceElement[] frames = error.getStackTrace();
        return error.getClass().getName() + "@" + (frames.length > 0 ? frames[0] : "");
    }
}
