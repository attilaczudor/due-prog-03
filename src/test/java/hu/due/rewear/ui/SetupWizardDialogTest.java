package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppContext.InitialData;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.AbstractButton;
import javax.swing.JButton;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Verifies that the first-run setup wizard and login screen build with resolved translations in both
 * languages without leaking missing keys or leaving implicit close defaults.
 */
class SetupWizardDialogTest {

    @TempDir
    Path tempDir;

    private static List<String> buttonLabels(Container root) {
        List<String> labels = new ArrayList<>();
        collectButtons(root, labels);
        return labels;
    }

    private static void collectButtons(Component c, List<String> labels) {
        if (c instanceof JButton b && b.getText() != null && !b.getText().isBlank()) {
            labels.add(b.getText());
        }
        if (c instanceof AbstractButton ab && !(c instanceof JButton) && ab.getText() != null && !ab.getText().isBlank()) {
            labels.add(ab.getText());
        }
        if (c instanceof Container container) {
            for (Component child : container.getComponents()) {
                collectButtons(child, labels);
            }
        }
    }

    @Test
    void setupDialogAndLoginScreenBuildInBothLanguages() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display");
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.forgetMissingKeys();
        AppContext ctx = new AppContext(new DatabaseManager(tempDir.resolve("ui.db")),
                new AppPreferences(tempDir.resolve("app.properties")), i18n, step -> { }, InitialData.AWAIT_SETUP);

        try {
            for (String language : new String[]{"en", "hu"}) {
                i18n.setLanguage(language);
                SwingUtilities.invokeAndWait(() -> {
                    SetupWizardDialog dialog = new SetupWizardDialog(ctx);
                    try {
                        dialog.pack();
                        assertNotNull(dialog.getContentPane());
                        assertEquals(WindowConstants.DO_NOTHING_ON_CLOSE, dialog.getDefaultCloseOperation());
                        assertFalse(dialog.getTitle().isBlank() || dialog.getTitle().contains("["));
                        List<String> dialogButtons = buttonLabels(dialog.getContentPane());
                        assertTrue(dialogButtons.size() >= 2, "Expected choice buttons in setup wizard: " + dialogButtons);
                        assertTrue(dialogButtons.stream().noneMatch(t -> t.contains("[")),
                                "Unresolved key in setup wizard buttons: " + dialogButtons);
                    } finally {
                        dialog.dispose();
                    }

                    LoginFrame login = new LoginFrame(ctx, () -> { });
                    try {
                        assertFalse(login.getTitle().isBlank() || login.getTitle().contains("["));
                        List<String> loginButtons = buttonLabels(login.getContentPane());
                        assertTrue(loginButtons.size() >= 2, "Expected login/role buttons: " + loginButtons);
                        assertTrue(loginButtons.stream().noneMatch(t -> t.contains("[")),
                                "Unresolved key in login buttons: " + loginButtons);
                    } finally {
                        login.dispose();
                    }
                });
            }
            assertTrue(i18n.missingKeys().isEmpty(), "Unexpected missing translation keys: " + i18n.missingKeys());
        } finally {
            i18n.setLanguage("en");
        }
    }
}
