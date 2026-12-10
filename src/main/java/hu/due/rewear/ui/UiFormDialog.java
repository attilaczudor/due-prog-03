package hu.due.rewear.ui;

import hu.due.rewear.i18n.I18nManager;

import javax.swing.JOptionPane;
import java.awt.Component;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Repeats modal input dialogs when submission fails validation or a service guard so users keep their
 * typed values instead of re-entering the entire form.
 */
public final class UiFormDialog {

    @FunctionalInterface
    public interface ThrowingAction {
        void run() throws Exception;
    }

    private UiFormDialog() {
    }

    /**
     * Shows {@code form} with localized Save/Cancel buttons and retries on any failure until the action
     * succeeds or the user cancels. Returns {@code true} when the action succeeded.
     */
    public static boolean run(Component parent, Object form, String title, I18nManager i18n, ThrowingAction action) {
        Objects.requireNonNull(i18n, "i18n");
        Objects.requireNonNull(action, "action");
        Object[] buttons = {i18n.t("common.save"), i18n.t("common.cancel")};
        return runLoop(
                () -> JOptionPane.showOptionDialog(parent, form, title, JOptionPane.DEFAULT_OPTION,
                        JOptionPane.PLAIN_MESSAGE, null, buttons, buttons[0]) == 0,
                action,
                i18n,
                message -> JOptionPane.showMessageDialog(parent, message, i18n.t("common.error"),
                        JOptionPane.ERROR_MESSAGE));
    }

    static boolean runLoop(BooleanSupplier prompt, ThrowingAction action, I18nManager i18n,
                           Consumer<String> onError) {
        Objects.requireNonNull(prompt, "prompt");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(i18n, "i18n");
        Objects.requireNonNull(onError, "onError");
        while (prompt.getAsBoolean()) {
            try {
                action.run();
                return true;
            } catch (Exception ex) {
                onError.accept(UiErrors.format(ex, i18n));
            }
        }
        return false;
    }
}
