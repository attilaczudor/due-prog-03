package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.ThemeManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.RotaShift;
import hu.due.rewear.model.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import java.awt.GraphicsEnvironment;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** Regression tests for Pass 80 UI reliability & cleanup (audit findings C33–C37). */
class UiReliabilityTest {

    @TempDir
    Path tempDir;

    private AppContext openContext() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("en");
        return new AppContext(
                new DatabaseManager(tempDir.resolve("ui-reliability.db")),
                new AppPreferences(tempDir.resolve("app.properties")),
                i18n);
    }

    private static User activeUser(AppContext ctx, RoleCode role) {
        return ctx.getUserDao().findAll().stream()
                .filter(u -> u.active() && u.roleCode() == role)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No active demo user for role " + role));
    }

    @Test
    void droppingCurrentModuleFromSidebarClearsItsHeaderActionsAndNavigatesToDashboard() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "MainFrame requires a display");
        AppContext ctx = openContext();
        User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        User sorter = activeUser(ctx, RoleCode.SORTER);
        ctx.getSession().login(manager);

        AtomicReference<MainFrame> frameRef = new AtomicReference<>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                MainFrame frame = new MainFrame(ctx, () -> { });
                frameRef.set(frame);
                frame.navigateTo(MainFrame.VIEW_INVOICES);
                assertEquals(MainFrame.VIEW_INVOICES, frame.currentViewKey());
                assertFalse(frame.isShowingDashboardHeaderBell(),
                        "Invoices view should replace the Dashboard notification bell with its own header controls");

                ctx.getSession().login(sorter);
                frame.rebuildSidebarNavigation();

                assertEquals(MainFrame.VIEW_DASHBOARD, frame.currentViewKey());
                assertTrue(frame.isShowingDashboardHeaderBell(),
                        "Dropping the active module should clear its header actions via navigateTo(DASHBOARD)");
                assertEquals(ctx.getI18n().t("dashboard.title").toUpperCase(Locale.ROOT), frame.activeViewTitle());
            });
        } finally {
            ctx.getSession().logout();
            MainFrame frame = frameRef.get();
            if (frame != null) {
                SwingUtilities.invokeAndWait(frame::dispose);
            }
            AsyncUiRunner.awaitPending();
        }
    }

    @Test
    void closingProfileSettingsDialogWithWindowXDisposesItAndUnregistersListeners() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "JDialog peer creation requires a display");
        AppContext ctx = openContext();
        User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);

        int baselineI18n = ctx.getI18n().listenerCount();
        int baselineTheme = ThemeManager.listenerCount();
        AtomicReference<ProfileSettingsDialog> dialogRef = new AtomicReference<>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                ProfileSettingsDialog dialog = new ProfileSettingsDialog(null, ctx, () -> { }, () -> { });
                dialogRef.set(dialog);
                assertEquals(WindowConstants.DISPOSE_ON_CLOSE, dialog.getDefaultCloseOperation());
                assertEquals(baselineI18n + 1, ctx.getI18n().listenerCount());
                assertEquals(baselineTheme + 1, ThemeManager.listenerCount());

                SwingUtilities.invokeLater(() ->
                        dialog.dispatchEvent(new WindowEvent(dialog, WindowEvent.WINDOW_CLOSING)));
                dialog.setVisible(true);

                assertFalse(dialog.isDisplayable(), "Closing with X must dispose rather than hide the dialog");
                assertEquals(baselineI18n, ctx.getI18n().listenerCount(),
                        "I18n listener must be removed on dispose");
                assertEquals(baselineTheme, ThemeManager.listenerCount(),
                        "Theme listener must be removed on dispose");
            });
        } finally {
            ProfileSettingsDialog dialog = dialogRef.get();
            if (dialog != null) {
                SwingUtilities.invokeAndWait(dialog::dispose);
            }
        }
    }

    @Test
    void everyUiDialogConfiguresAnExplicitCloseOperation() throws IOException {
        Path uiDir = Path.of("src/main/java/hu/due/rewear/ui");
        assertTrue(Files.isDirectory(uiDir), "Expected UI source directory at " + uiDir);

        Pattern closeOp = Pattern.compile(
                "setDefaultCloseOperation\\(\\s*(?:(?:JDialog|WindowConstants)\\.)?(DISPOSE_ON_CLOSE|DO_NOTHING_ON_CLOSE)\\s*\\)");
        List<String> failures = new ArrayList<>();

        try (var files = Files.list(uiDir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String src = Files.readString(file);
                boolean hasDialogClassOrConstructor = src.contains("extends JDialog") || src.contains("new JDialog(");
                if (!hasDialogClassOrConstructor) {
                    continue;
                }
                Matcher matcher = closeOp.matcher(src);
                if (!matcher.find()) {
                    failures.add(file.getFileName() + " missing explicit DISPOSE_ON_CLOSE / DO_NOTHING_ON_CLOSE");
                }
            }
        }

        assertEquals(List.of(), failures, "Dialogs left with HIDE_ON_CLOSE leak listeners/peers: " + failures);
    }

    @Test
    void sortingStocktakeAndHandoverSeparateWriteErrorsFromRefreshErrors() throws Exception {
        AppContext ctx = openContext();
        User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);

        SwingUtilities.invokeAndWait(() -> {
            // SortingView
            SortingView sorting = new SortingView(ctx);
            AtomicBoolean refreshRan = new AtomicBoolean();
            List<String> messages = new ArrayList<>();
            List<Integer> types = new ArrayList<>();
            sorting.runGuardedAction(
                    () -> { throw UserFacingException.invalidState("error.sorting.weight_decimals", "Bag weight failed"); },
                    () -> refreshRan.set(true),
                    (msg, type) -> {
                        messages.add(msg);
                        types.add(type);
                    });
            assertFalse(refreshRan.get(), "Refresh must not run after a failed write");
            assertEquals(List.of(ctx.getI18n().t("error.sorting.weight_decimals")), messages);
            assertEquals(List.of(JOptionPane.ERROR_MESSAGE), types);

            messages.clear();
            types.clear();
            sorting.runGuardedAction(
                    () -> { /* write succeeded */ },
                    () -> { throw new IllegalStateException("SQLITE_BUSY"); },
                    (msg, type) -> {
                        messages.add(msg);
                        types.add(type);
                    });
            assertEquals(1, messages.size());
            assertTrue(messages.get(0).contains("saved")
                            && messages.get(0).contains(ctx.getI18n().t("common.unexpected_error"))
                            && !messages.get(0).contains("SQLITE_BUSY"),
                    "Refresh failure must say the change was saved without leaking raw internals: " + messages.get(0));
            assertEquals(List.of(JOptionPane.WARNING_MESSAGE), types);

            // StocktakeView
            StocktakeView stocktake = new StocktakeView(ctx);
            AtomicBoolean stocktakeRefreshRan = new AtomicBoolean();
            stocktake.guarded(() -> { throw UserFacingException.invalidState("error.stocktake.already_closed", "Count failed"); },
                    () -> stocktakeRefreshRan.set(true));
            assertFalse(stocktakeRefreshRan.get(), "Refresh must not run after a failed count");
            assertTrue(stocktake.feedbackText().contains(ctx.getI18n().t("error.stocktake.already_closed")));

            stocktake.guarded(() -> { /* write succeeded */ }, () -> { throw new IllegalStateException("locked"); });
            assertTrue(stocktake.feedbackText().contains("saved")
                            && stocktake.feedbackText().contains(ctx.getI18n().t("common.unexpected_error")),
                    "StocktakeView must report refresh failure distinctly from write failure: " + stocktake.feedbackText());

            // HandoverView
            HandoverView handover = new HandoverView(ctx);
            AtomicBoolean handoverRefreshRan = new AtomicBoolean();
            handover.guarded(() -> { throw UserFacingException.invalidInput("error.handover.shift_required", "Bad handover input"); },
                    () -> handoverRefreshRan.set(true));
            assertFalse(handoverRefreshRan.get());
            assertTrue(handover.feedbackText().contains(ctx.getI18n().t("error.handover.shift_required")));

            handover.guarded(() -> { /* write succeeded */ }, () -> { throw new IllegalStateException("disk busy"); });
            assertTrue(handover.feedbackText().contains("saved")
                            && handover.feedbackText().contains(ctx.getI18n().t("common.unexpected_error")),
                    "HandoverView must report refresh failure distinctly from write failure: " + handover.feedbackText());
        });
        AsyncUiRunner.awaitPending();
    }

    @Test
    void handoverRefreshPropagatesLoadErrorsInsteadOfShowingNoHandover() throws Exception {
        AppContext ctx = openContext();
        User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        User sorter = activeUser(ctx, RoleCode.SORTER);
        ctx.getSession().login(manager);

        var handoverRef = new AtomicReference<HandoverView>();
        var beforeDocRef = new AtomicReference<String>();
        SwingUtilities.invokeAndWait(() -> {
            HandoverView handover = new HandoverView(ctx);
            handoverRef.set(handover);
            handover.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> {
            HandoverView handover = handoverRef.get();
            String beforeDoc = handover.documentText();
            beforeDocRef.set(beforeDoc);

            handover.pinShiftForTest("not-a-date", "MORNING");
            handover.refreshData();
            assertTrue(handover.feedbackText().contains(ctx.getI18n().t("common.warning")),
                    "Invalid date input must surface a warning: " + handover.feedbackText());
            assertEquals(beforeDoc, handover.documentText(),
                    "Invalid date input must not overwrite the displayed sheet with 'no handover'");

            handover.pinShiftForTest("2026-12-09", "MORNING");
            ctx.getSession().login(sorter);
            assertThrows(IllegalStateException.class,
                    () -> handover.loadSnapshot(true, LocalDate.of(2026, 12, 9), RotaShift.ShiftCode.MORNING),
                    "Load/access failure during service.find must propagate instead of showing 'no handover'");
            handover.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> {
            HandoverView handover = handoverRef.get();
            assertTrue(handover.feedbackText().contains(ctx.getI18n().t("common.warning")),
                    "Async load failure must surface a warning: " + handover.feedbackText());
            assertEquals(beforeDocRef.get(), handover.documentText(),
                    "Failed handover load must not replace the sheet with 'handover.none_for_shift'");
        });
    }

    @Test
    void invoicesViewConfirmsDraftIssueAndReceiptRemovalBeforeMutating() throws Exception {
        AppContext ctx = openContext();
        User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);

        Invoice draft = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null,
                "Test Buyer", "12345678-2-42", "Budapest", "buyer@example.com",
                "Sorted textiles", new BigDecimal("10"), "kg", new BigDecimal("5.00"),
                new BigDecimal("27"), LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 20),
                InvoiceStatus.DRAFT, manager.id());

        Path png = tempDir.resolve("receipt.png");
        Files.write(png, new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0});
        Invoice withReceipt = ctx.getReceiptVaultService().attachReceipt(draft.id(), png, manager.id());

        SwingUtilities.invokeAndWait(() -> {
            InvoicesView view = new InvoicesView(ctx);

            // Declining Draft -> ISSUED keeps DRAFT
            AtomicInteger promptCount = new AtomicInteger();
            assertFalse(view.handleStatusUpdate(null, withReceipt, InvoiceStatus.ISSUED, () -> {
                promptCount.incrementAndGet();
                return false;
            }));
            assertEquals(1, promptCount.get());
            assertEquals(InvoiceStatus.DRAFT, ctx.getInvoiceDao().findById(draft.id()).orElseThrow().status());

            // Confirming Draft -> ISSUED transitions status
            assertTrue(view.handleStatusUpdate(null, withReceipt, InvoiceStatus.ISSUED, () -> {
                promptCount.incrementAndGet();
                return true;
            }));
            assertEquals(2, promptCount.get());
            Invoice issued = ctx.getInvoiceDao().findById(draft.id()).orElseThrow();
            assertEquals(InvoiceStatus.ISSUED, issued.status());

            // Reversible ISSUED -> PAID does not trigger the irreversible Draft -> ISSUED prompt
            assertTrue(view.handleStatusUpdate(null, issued, InvoiceStatus.PAID, () -> {
                promptCount.incrementAndGet();
                return false;
            }));
            assertEquals(2, promptCount.get());
            assertEquals(InvoiceStatus.PAID, ctx.getInvoiceDao().findById(draft.id()).orElseThrow().status());

            // Declining receipt removal preserves attachment; confirming removes it
            assertFalse(view.removeReceiptAttachment(null, issued, manager.id(), () -> {
                promptCount.incrementAndGet();
                return false;
            }));
            assertEquals(3, promptCount.get());
            assertTrue(ctx.getInvoiceDao().findById(draft.id()).orElseThrow().hasAttachment());

            assertTrue(view.removeReceiptAttachment(null, issued, manager.id(), () -> {
                promptCount.incrementAndGet();
                return true;
            }));
            assertEquals(4, promptCount.get());
            assertFalse(ctx.getInvoiceDao().findById(draft.id()).orElseThrow().hasAttachment());
        });
        AsyncUiRunner.awaitPending();
    }

    @Test
    void chatAndStoppageTimestampsIncludeTheYearSoNewYearSortsChronologically() {
        LocalDateTime dec = LocalDateTime.of(2026, 12, 31, 23, 55);
        LocalDateTime jan = LocalDateTime.of(2027, 1, 1, 0, 5);

        String chatDec = MessagesView.formatTimestamp(dec);
        String chatJan = MessagesView.formatTimestamp(jan);
        assertEquals("2026-12-31 23:55", chatDec);
        assertEquals("2027-01-01 00:05", chatJan);
        assertTrue(chatDec.compareTo(chatJan) < 0);

        String stopDec = SortingView.formatStamp(dec);
        String stopJan = SortingView.formatStamp(jan);
        assertEquals("2026-12-31 23:55", stopDec);
        assertEquals("2027-01-01 00:05", stopJan);
        assertTrue(stopDec.compareTo(stopJan) < 0);
    }
}
