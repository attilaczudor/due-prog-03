package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.RotaShift;
import hu.due.rewear.service.ShiftHandoverService;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Container;
import java.awt.Cursor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runtime tests and architectural guards for off-EDT view refreshes (audit finding C29).
 */
class AsyncViewRefreshTest {

    private static final List<String> ASYNC_VIEWS = List.of(
            "InventoryView.java",
            "DashboardView.java",
            "SortingView.java",
            "HandoverView.java",
            "OrdersView.java",
            "InvoicesView.java",
            "NotificationsView.java",
            "TodoView.java",
            "TransportView.java",
            "EmailView.java",
            "MessagesView.java"
    );

    private static final List<String> TIMER_POLLED_VIEWS = List.of(
            "SortingView.java",
            "NotificationsView.java",
            "TodoView.java",
            "TransportView.java",
            "EmailView.java",
            "MessagesView.java"
    );

    @TempDir
    Path tempDir;

    private AppContext openDemoContext() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("en");
        AppContext ctx = new AppContext(
                new DatabaseManager(tempDir.resolve("async-views.db")),
                new AppPreferences(tempDir.resolve("app.properties")),
                i18n);
        var manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);
        return ctx;
    }

    @Test
    void awaitPendingWaitsForEdtDoneCallbackNotJustBackgroundWork() throws Exception {
        AtomicBoolean callbackRan = new AtomicBoolean(false);
        AsyncUiRunner.runLatest("async:test_await", null,
                () -> {
                    Thread.sleep(30);
                    return "done";
                },
                value -> callbackRan.set("done".equals(value)),
                err -> { });

        AsyncUiRunner.awaitPending();
        assertTrue(callbackRan.get(), "awaitPending() must not return before done() runs on the EDT");
    }

    @Test
    void supersededOwnerRefreshDoesNotLeaveWaitCursorStuckWhenBackgroundRefreshWins() throws Exception {
        JPanel owner = new JPanel();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicReference<String> delivered = new AtomicReference<>();

        SwingUtilities.invokeAndWait(() -> {
            AsyncUiRunner.runLatest("async:test_cursor", owner, () -> {
                firstStarted.countDown();
                releaseFirst.await(5, TimeUnit.SECONDS);
                return "manual";
            }, delivered::set, err -> { });
            assertEquals(Cursor.WAIT_CURSOR, owner.getCursor().getType());
        });

        assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

        SwingUtilities.invokeAndWait(() ->
                AsyncUiRunner.runLatest("async:test_cursor", null, () -> "background", delivered::set, err -> { }));

        releaseFirst.countDown();
        AsyncUiRunner.awaitPending();

        SwingUtilities.invokeAndWait(() -> {
            assertEquals("background", delivered.get());
            assertEquals(Cursor.DEFAULT_CURSOR, owner.getCursor().getType(),
                    "Wait cursor must be restored even when a background refresh supersedes an owner-bound refresh");
        });
    }

    @Test
    void heavyAndTimerViewsLoadSeededWorkspaceDataAsynchronously() throws Exception {
        AppContext ctx = openDemoContext();

        var dashboardRef = new AtomicReference<DashboardView>();
        var handoverRef = new AtomicReference<HandoverView>();
        var ordersRef = new AtomicReference<OrdersView>();
        var invoicesRef = new AtomicReference<InvoicesView>();
        var sortingRef = new AtomicReference<SortingView>();
        var notificationsRef = new AtomicReference<NotificationsView>();
        var todoRef = new AtomicReference<TodoView>();
        var putawayRef = new AtomicReference<TransportView>();
        var stagingRef = new AtomicReference<TransportView>();
        var emailRef = new AtomicReference<EmailView>();
        var messagesRef = new AtomicReference<MessagesView>();

        try {
            SwingUtilities.invokeAndWait(() -> {
                dashboardRef.set(new DashboardView(ctx));
                handoverRef.set(new HandoverView(ctx));
                ordersRef.set(new OrdersView(ctx));
                invoicesRef.set(new InvoicesView(ctx));
                sortingRef.set(new SortingView(ctx));
                notificationsRef.set(new NotificationsView(ctx, null));
                todoRef.set(new TodoView(ctx, null));
                putawayRef.set(new TransportView(ctx, TransportView.Mode.PUTAWAY));
                stagingRef.set(new TransportView(ctx, TransportView.Mode.STAGING));
                emailRef.set(new EmailView(ctx));
                messagesRef.set(new MessagesView(ctx));

                dashboardRef.get().refreshData();
                handoverRef.get().refreshData();
                ordersRef.get().refreshData();
                invoicesRef.get().refreshData();
                sortingRef.get().refreshDataInBackground();
                notificationsRef.get().refreshDataInBackground();
                todoRef.get().refreshDataInBackground();
                putawayRef.get().refreshDataInBackground();
                stagingRef.get().refreshDataInBackground();
                emailRef.get().refreshDataInBackground();
                messagesRef.get().refreshDataInBackground();
            });

            AsyncUiRunner.awaitPending();

            SwingUtilities.invokeAndWait(() -> {
                List<JLabel> dashboardLabels = collect(dashboardRef.get(), JLabel.class);
                assertTrue(dashboardLabels.stream().anyMatch(l -> l.getText() != null && l.getText().contains("kg")
                                && !l.getText().startsWith("0 ")),
                        "Dashboard KPI weight should reflect seeded inventory after async load");

                assertFalse(handoverRef.get().documentText().isBlank(),
                        "HandoverView should render sheet text after async load");

                List<JTable> orderTables = collect(ordersRef.get(), JTable.class);
                assertTrue(orderTables.stream().anyMatch(t -> t.getRowCount() > 0),
                        "OrdersView should populate seeded orders after async load");

                List<JTable> invoiceTables = collect(invoicesRef.get(), JTable.class);
                assertTrue(invoiceTables.stream().anyMatch(t -> t.getRowCount() > 0),
                        "InvoicesView should populate seeded invoices after async load");

                assertFalse(sortingRef.get().purchaseChannelsDisplayedForTest().isEmpty(),
                        "SortingView should populate seeded purchases after background refresh");

                assertFalse(collect(notificationsRef.get(), JTable.class).isEmpty());
                assertFalse(collect(todoRef.get(), JTable.class).isEmpty());
                assertFalse(collect(putawayRef.get(), JTable.class).isEmpty());
                assertFalse(collect(stagingRef.get(), JTable.class).isEmpty());
                assertFalse(collect(emailRef.get(), JTable.class).isEmpty());
                assertTrue(collect(messagesRef.get(), Component.class).stream()
                                .filter(JList.class::isInstance)
                                .anyMatch(c -> ((JList<?>) c).getModel().getSize() > 0),
                        "MessagesView should populate seeded chat rooms after background refresh");
            });
        } finally {
            AsyncUiRunner.awaitPending();
        }
    }

    @Test
    void handoverRefreshEscalatesStaleIssuesOffTheEdt() throws Exception {
        AppContext ctx = openDemoContext();
        BusinessClock.useForTesting(Clock.fixed(Instant.parse("2030-02-26T15:00:00Z"), BusinessClock.ZONE));
        try {
            LocalDate oldDay = BusinessClock.today();
            long managerId = ctx.getSession().requireCurrentUser().id();
            ctx.getShiftHandoverService().submit(new ShiftHandoverService.NewHandover(
                    oldDay,
                    RotaShift.ShiftCode.MORNING,
                    "Ready",
                    "Full crew",
                    "Clear",
                    "Overdue belt check",
                    List.of(new ShiftHandoverService.NewIssue("Belt tension slipping", managerId, oldDay.plusDays(1)))));

            BusinessClock.useForTesting(Clock.fixed(Instant.parse("2030-03-01T08:00:00Z"), BusinessClock.ZONE));
            var handoverRef = new AtomicReference<HandoverView>();
            SwingUtilities.invokeAndWait(() -> {
                HandoverView view = new HandoverView(ctx);
                handoverRef.set(view);
                view.refreshData();
            });

            AsyncUiRunner.awaitPending();

            boolean escalated = ctx.getShiftHandoverService().openIssues().stream()
                    .anyMatch(issue -> "Belt tension slipping".equals(issue.summary()) && issue.escalated());
            assertTrue(escalated, "HandoverView async refresh must escalate overdue issues off the EDT");
            SwingUtilities.invokeAndWait(() ->
                    assertTrue(handoverRef.get().feedbackText().isBlank(),
                            "Expected clean refresh feedback, got: " + handoverRef.get().feedbackText()));
        } finally {
            AsyncUiRunner.awaitPending();
            BusinessClock.resetForTesting();
        }
    }

    @Test
    void allHeavyAndTimerViewsUseAsyncUiRunnerRunLatestAndMainFrameUsesBackgroundRefresh() throws IOException {
        Path uiDir = Path.of("src/main/java/hu/due/rewear/ui");
        List<String> violations = new ArrayList<>();

        for (String fileName : ASYNC_VIEWS) {
            String src = Files.readString(uiDir.resolve(fileName), StandardCharsets.UTF_8);
            if (!src.contains("AsyncUiRunner.runLatest(")) {
                violations.add(fileName + " must offload refreshes via AsyncUiRunner.runLatest(...)");
            }
        }

        for (String fileName : TIMER_POLLED_VIEWS) {
            String src = Files.readString(uiDir.resolve(fileName), StandardCharsets.UTF_8);
            if (!src.contains("void refreshDataInBackground()")) {
                violations.add(fileName + " is polled by MainFrame autoRefreshTimer and must implement refreshDataInBackground()");
            }
        }

        String mainFrameSrc = Files.readString(uiDir.resolve("MainFrame.java"), StandardCharsets.UTF_8);
        int timerMethod = mainFrameSrc.indexOf("private void performBackgroundAutoRefresh()");
        int afterTimerMethod = mainFrameSrc.indexOf("void performLogout()", timerMethod);
        assertTrue(timerMethod >= 0 && afterTimerMethod > timerMethod, "MainFrame.performBackgroundAutoRefresh() not found");
        String timerBody = mainFrameSrc.substring(timerMethod, afterTimerMethod);
        if (!timerBody.contains("refreshDataInBackground()")) {
            violations.add("MainFrame.performBackgroundAutoRefresh() must call refreshDataInBackground()");
        }
        if (timerBody.contains(".refreshData();")) {
            violations.add("MainFrame.performBackgroundAutoRefresh() must not call synchronous refreshData()");
        }

        String dashboardSrc = Files.readString(uiDir.resolve("DashboardView.java"), StandardCharsets.UTF_8);
        int rebuildCharts = dashboardSrc.indexOf("private void rebuildCharts()");
        int afterRebuildCharts = dashboardSrc.indexOf("@Override", rebuildCharts);
        String rebuildBody = dashboardSrc.substring(rebuildCharts, afterRebuildCharts);
        if (rebuildBody.contains("ctx.getPackageDao()")) {
            violations.add("DashboardView.rebuildCharts() must render cached stats rather than querying PackageDao on the EDT");
        }

        String ordersSrc = Files.readString(uiDir.resolve("OrdersView.java"), StandardCharsets.UTF_8);
        int renderSelected = ordersSrc.indexOf("private void renderSelectedOrder(boolean reloadItems)");
        int afterRenderSelected = ordersSrc.indexOf("private void renderItemsTable", renderSelected);
        String renderBody = ordersSrc.substring(renderSelected, afterRenderSelected);
        if (renderBody.contains("ctx.getFinanceConfigDao()")) {
            violations.add("OrdersView.renderSelectedOrder() must use cached currency metadata rather than querying FinanceConfigDao on the EDT");
        }

        assertEquals(List.of(), violations, "Off-EDT view refresh architectural violations: " + violations);
    }

    private static <T extends Component> List<T> collect(Container root, Class<T> type) {
        List<T> found = new ArrayList<>();
        collectInto(root, type, found);
        return found;
    }

    private static <T extends Component> void collectInto(Container root, Class<T> type, List<T> into) {
        for (Component child : root.getComponents()) {
            if (type.isInstance(child)) {
                into.add(type.cast(child));
            }
            if (child instanceof Container nested) {
                collectInto(nested, type, into);
            }
        }
    }
}
