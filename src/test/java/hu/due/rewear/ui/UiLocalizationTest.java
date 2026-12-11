package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.AppNotification;
import hu.due.rewear.model.CollectionChannel;
import hu.due.rewear.model.LotLegalStatus;
import hu.due.rewear.model.LossGroup;
import hu.due.rewear.model.RotaShift.ShiftCode;
import hu.due.rewear.model.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.AbstractButton;
import javax.swing.JButton;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** Tests and architectural guard for localized UI enum/status rendering and file filters (audit finding C31). */
class UiLocalizationTest {

    private static final Pattern HARDCODED_FILE_FILTER =
            Pattern.compile("FileNameExtensionFilter\\s*\\(\\s*\"");

    @TempDir
    Path tempDir;

    private static I18nManager freshI18n() {
        return new I18nManager();
    }

    private static List<String> buttonLabels(Container root) {
        List<String> labels = new ArrayList<>();
        collectButtons(root, labels);
        return labels;
    }

    private static void collectButtons(Component c, List<String> labels) {
        if (c instanceof JButton b && b.getText() != null && !b.getText().isBlank()) {
            labels.add(b.getText());
        } else if (c instanceof AbstractButton ab && ab.getText() != null && !ab.getText().isBlank()) {
            labels.add(ab.getText());
        }
        if (c instanceof Container container) {
            for (Component child : container.getComponents()) {
                collectButtons(child, labels);
            }
        }
    }

    @Test
    void adminAuditTabAndNewUiKeysResolveCleanlyInEnglishAndHungarian() {
        I18nManager i18n = freshI18n();
        assertEquals("Log", i18n.tForLanguage("en", "admin.tab.audit"));
        assertEquals("Napló", i18n.tForLanguage("hu", "admin.tab.audit"));
        assertNotEquals("Log", i18n.tForLanguage("hu", "admin.tab.audit"));

        for (String key : List.of(
                "scanner.status.unregistered",
                "file.filter.images",
                "file.filter.receipt",
                "file.filter.csv",
                "file.filter.backup_zip",
                "file.filter.backup_all",
                "file.filter.pdf",
                "file.filter.png")) {
            String en = i18n.tForLanguage("en", key);
            String hu = i18n.tForLanguage("hu", key);
            assertFalse(en.startsWith("["), "Missing EN key: " + key);
            assertFalse(hu.startsWith("["), "Missing HU key: " + key);
            assertNotEquals(en, hu, "Expected Hungarian translation to differ from English for " + key);
        }

        assertTrue(i18n.tForLanguage("en", "admin.db.file_info", "/tmp/db", "42").contains("/tmp/db"));
        assertTrue(i18n.tForLanguage("hu", "admin.db.file_info", "/tmp/db", "42").startsWith("Fájl: "));
    }

    @Test
    void personalTodoDateIsADeadlineNotAPaymentDeadline() throws Exception {
        I18nManager i18n = freshI18n();
        AppContext ctx = new AppContext(new DatabaseManager(tempDir.resolve("todo-label.db")),
                new AppPreferences(tempDir.resolve("todo-label.properties")), i18n);
        i18n.setLanguage("hu");
        SwingUtilities.invokeAndWait(() -> {
            TodoView view = new TodoView(ctx, target -> { });
            List<JTable> tables = new ArrayList<>();
            collectTables(view, tables);
            JTable personal = tables.stream().filter(t -> "✓".equals(t.getColumnName(0))).findFirst().orElseThrow();
            assertEquals("HATÁRIDŐ", personal.getColumnName(3));
        });
    }

    private static void collectTables(Component c, List<JTable> tables) {
        if (c instanceof JTable table) tables.add(table);
        if (c instanceof Container container) {
            for (Component child : container.getComponents()) collectTables(child, tables);
        }
    }

    @Test
    void emailStatusesAndNotificationCategoriesLocalizeInBothLanguages() {
        I18nManager en = freshI18n();
        en.setLanguage("en");
        I18nManager hu = freshI18n();
        hu.setLanguage("hu");

        List<String> emailStatuses = List.of(
                "DELIVERED",
                "DELIVERED (INTERNAL)",
                "DRAFT",
                "SIMULATED (EXTERNAL SMTP)",
                "SIMULATED (EXTERNAL IMAP)",
                "RECEIVED (IMAP: imap.rewear-wms.hu:993)");

        for (String raw : emailStatuses) {
            String enText = EmailView.localizeDeliveryStatus(raw, en);
            String huText = EmailView.localizeDeliveryStatus(raw, hu);
            assertFalse(enText.isBlank() || enText.contains("["));
            assertFalse(huText.isBlank() || huText.contains("["));
            assertNotEquals(enText, huText, "Expected localized email status in HU for " + raw);
            assertFalse(huText.contains("SIMULATED") || huText.contains("DELIVERED")
                    || huText.contains("DRAFT") || huText.startsWith("RECEIVED"),
                    "Untranslated email status in HU: " + huText);
        }

        for (String category : List.of(
                AppNotification.CAT_SORTING,
                AppNotification.CAT_PUTAWAY,
                AppNotification.CAT_ORDER_STAGING,
                AppNotification.CAT_ORDER_READY,
                AppNotification.CAT_INVOICE,
                AppNotification.CAT_SYSTEM)) {
            String enCat = NotificationsView.localizeCategory(category, en);
            String huCat = NotificationsView.localizeCategory(category, hu);
            assertFalse(enCat.isBlank() || enCat.contains("["));
            assertFalse(huCat.isBlank() || huCat.contains("["));
            assertNotEquals(category, huCat, "Expected localized category in HU for " + category);
            assertNotEquals(enCat, huCat, "Expected distinct HU notification category for " + category);
        }
    }

    @Test
    void handoverAndSortingRenderLocalizedEnumLabelsInHungarian() throws Exception {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        try {
            AppContext ctx = new AppContext(
                    new DatabaseManager(tempDir.resolve("ui-localization.db")),
                    new AppPreferences(tempDir.resolve("app.properties")),
                    i18n);
            i18n.setLanguage("hu");
            assertEquals("hu", i18n.getActiveLanguage());
            User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
            ctx.getSession().login(manager);

            var sortingRef = new AtomicReference<SortingView>();
            SwingUtilities.invokeAndWait(() -> {
                HandoverView handover = new HandoverView(ctx);
                handover.pinShiftForTest("2026-12-09", ShiftCode.MORNING.name());
                assertEquals(i18n.t("rota.shift.MORNING"), handover.selectedShiftLabelForTest());
                assertNotEquals("MORNING", handover.selectedShiftLabelForTest());

                SortingView sorting = new SortingView(ctx);
                sorting.applyTranslations();
                sortingRef.set(sorting);
            });
            AsyncUiRunner.awaitPending();
            SwingUtilities.invokeAndWait(() -> {
                List<String> channels = sortingRef.get().purchaseChannelsDisplayedForTest();
                assertFalse(channels.isEmpty(), "Demo workspace should display seeded purchase lots");
                for (CollectionChannel channel : CollectionChannel.values()) {
                    assertFalse(channels.contains(channel.name()),
                            "Purchases table leaked raw enum name: " + channels);
                }
            });
        } finally {
            AsyncUiRunner.awaitPending();
            i18n.loadBundledDefault();
            i18n.setLanguage("en");
        }
    }

    @Test
    void loginFrameLocalizesSuperAdminAdminAndManagerButtonsInHungarian() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "LoginFrame requires a display");
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        try {
            AppContext ctx = new AppContext(
                    new DatabaseManager(tempDir.resolve("login-localization.db")),
                    new AppPreferences(tempDir.resolve("app.properties")),
                    i18n);
            i18n.setLanguage("hu");
            SwingUtilities.invokeAndWait(() -> {
                LoginFrame login = new LoginFrame(ctx, () -> { });
                try {
                    List<String> buttons = buttonLabels(login.getContentPane());
                    assertFalse(buttons.contains("SUPERADMIN"), "Raw SUPERADMIN button text leaked: " + buttons);
                    assertTrue(buttons.contains(i18n.t("role.SUPER_ADMIN")), buttons.toString());
                    assertTrue(buttons.contains(i18n.t("role.ADMIN")), buttons.toString());
                    assertTrue(buttons.contains(i18n.t("role.MANAGER")), buttons.toString());
                } finally {
                    login.dispose();
                }
            });
        } finally {
            i18n.loadBundledDefault();
            i18n.setLanguage("en");
        }
    }

    @Test
    void noUiSourceUsesHardcodedFileFiltersOrRawEnumDisplays() throws IOException {
        Path uiDir = Path.of("src/main/java/hu/due/rewear/ui");
        assertTrue(Files.isDirectory(uiDir), "Expected UI source directory at " + uiDir);

        List<String> violations = new ArrayList<>();
        try (var files = Files.list(uiDir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String name = file.getFileName().toString();
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String trimmed = lines.get(i).trim();
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                        continue;
                    }
                    if (HARDCODED_FILE_FILTER.matcher(trimmed).find()) {
                        violations.add(name + ":" + (i + 1) + " hardcoded FileNameExtensionFilter");
                    }
                    if (trimmed.contains("CollectionChannel.values()") && trimmed.contains("JComboBox")) {
                        violations.add(name + ":" + (i + 1) + " raw CollectionChannel.values() JComboBox");
                    }
                    if (trimmed.contains("new JComboBox<>(new hu.due.rewear.model.LotLegalStatus[]")) {
                        violations.add(name + ":" + (i + 1) + " raw LotLegalStatus JComboBox");
                    }
                    if (trimmed.contains("collectionChannel().name()")
                            && !trimmed.contains("\"purchase.channel.\"")) {
                        violations.add(name + ":" + (i + 1) + " raw collectionChannel().name() display");
                    }
                    if (trimmed.contains("\"UNREGISTERED\"")) {
                        violations.add(name + ":" + (i + 1) + " hardcoded UNREGISTERED literal");
                    }
                    if (trimmed.contains("\"SUPERADMIN\"")) {
                        violations.add(name + ":" + (i + 1) + " hardcoded SUPERADMIN literal");
                    }
                    if (trimmed.contains("\"FILE: \"")) {
                        violations.add(name + ":" + (i + 1) + " hardcoded FILE: prefix");
                    }
                }
            }
        }

        // Also keep unused enum helper imports clean if refactored later
        assertTrue(LossGroup.values().length > 0 && LotLegalStatus.values().length > 0);
        assertEquals(List.of(), violations,
                "UI sources must localize enum renders, status pills and file filters: " + violations);
        assertFalse(UiLocalizationTest.class.getSimpleName().toLowerCase(Locale.ROOT).isEmpty());
    }
}
