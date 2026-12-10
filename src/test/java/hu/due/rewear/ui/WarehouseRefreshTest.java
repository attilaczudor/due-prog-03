package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.InventoryPackageDao.AmbiguousQrCodeException;
import hu.due.rewear.fixtures.PackageQrFixture;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.AppNotification;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.WarehouseLocation;
import hu.due.rewear.service.LocalPutawayExchange;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WarehouseRefreshTest {
    @TempDir
    Path tempDir;

    private AppContext ctx;
    private long managerId;

    @BeforeEach
    void openWorkspace() {
        var i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("en");
        ctx = new AppContext(new DatabaseManager(tempDir.resolve("refresh.db")),
                new AppPreferences(tempDir.resolve("app.properties")), i18n);
        var manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);
        managerId = manager.id();
    }

    @Test
    void notificationsRetainTheSelectedRecordWhenAnotherArrives() throws Exception {
        var notices = ctx.getNotificationService();
        notices.notifyUser(managerId, AppNotification.CAT_SYSTEM, "Current alert", "Read this", null);
        var viewRef = new AtomicReference<NotificationsView>();
        var tableRef = new AtomicReference<JTable>();
        SwingUtilities.invokeAndWait(() -> {
            var view = new NotificationsView(ctx, null);
            viewRef.set(view);
            view.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> {
            var view = viewRef.get();
            var table = tableContaining(view, 2, "Current alert");
            tableRef.set(table);
            table.getRowSorter().toggleSortOrder(2);
            select(table, 2, "Current alert");

            notices.notifyUser(managerId, AppNotification.CAT_SYSTEM, "Another alert", "Read after", null);
            view.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> assertEquals(List.of("Current alert"), selectedText(tableRef.get(), 2)));
    }

    @Test
    void todoRefreshRetainsAnOrderWhoseUrgencyChangesAndClearsADeletedPersonalTask() throws Exception {
        var todos = ctx.getTodoService();
        long personal = todos.addPersonalTodo(managerId, "Check the dock", "HIGH", null);
        var orders = ctx.getOrderService();
        long customer = ctx.getCustomerDao().findAll(true).get(0).id();
        var order = orders.createOrder(customer, "Refresh example", managerId);
        var viewRef = new AtomicReference<TodoView>();
        var systemRef = new AtomicReference<JTable>();
        var privateRef = new AtomicReference<JTable>();
        var beforeRef = new AtomicReference<String>();
        SwingUtilities.invokeAndWait(() -> {
            var view = new TodoView(ctx, null);
            viewRef.set(view);
            view.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> {
            var view = viewRef.get();
            var system = tableContaining(view, 2, order.orderNumber());
            var privateTasks = tableContaining(view, 2, "Check the dock");
            systemRef.set(system);
            privateRef.set(privateTasks);
            select(system, 2, order.orderNumber());
            select(privateTasks, 2, "Check the dock");

            beforeRef.set(selectedText(system, 2).get(0));
            orders.markCustomerArrived(order.id());
            todos.addPersonalTodo(managerId, "An unrelated task", "HIGH", null);
            view.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> {
            var refreshed = selectedText(systemRef.get(), 2);
            assertEquals(1, refreshed.size());
            assertTrue(refreshed.get(0).contains(order.orderNumber()));
            assertFalse(beforeRef.get().equals(refreshed.get(0)), "The same order now has a different summary");
            assertEquals(List.of("Check the dock"), selectedText(privateRef.get(), 2));

            orders.cancelOrder(order.id(), managerId);
            todos.deletePersonalTodo(personal);
            viewRef.get().refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> {
            assertEquals(List.of(), selectedText(systemRef.get(), 2));
            assertEquals(List.of(), selectedText(privateRef.get(), 2));
        });
    }

    @Test
    void putawayRetainsTheRemainingSelectedPackageAfterAnotherMoves() throws Exception {
        var station = location(LocationType.OPERATOR_STATION);
        var shelf = location(LocationType.STORAGE);
        var packages = packagesAt(station);
        var viewRef = new AtomicReference<TransportView>();
        var tableRef = new AtomicReference<JTable>();
        SwingUtilities.invokeAndWait(() -> {
            var view = new TransportView(ctx, TransportView.Mode.PUTAWAY);
            viewRef.set(view);
            view.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> {
            var view = viewRef.get();
            var table = tableContaining(view, 1, packages.get(0).qrCode());
            tableRef.set(table);
            table.getRowSorter().toggleSortOrder(1);
            select(table, 1, packages.get(0).qrCode());
            select(table, 1, packages.get(1).qrCode());

            ctx.getInventoryService().relocatePackage(packages.get(0).id(), shelf.id(), "Put away", managerId);
            view.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() ->
                assertEquals(List.of(packages.get(1).qrCode()), selectedText(tableRef.get(), 1)));
    }

    @Test
    void putawayScanMovesStandaloneAndRecordsAnEnrolledOperatorsMove() throws Exception {
        var from = location(LocationType.OPERATOR_STATION);
        var shelf = location(LocationType.STORAGE);
        var dock = location(LocationType.DISPATCH_ZONE);
        var packages = packagesAt(from);
        var exchange = ctx.getLocalPutawayExchange();
        var supervisor = ctx.getSession().requireCurrentUser();
        var forklift = ctx.getUserDao().findByUsername("forklift").orElseThrow();

        SwingUtilities.invokeAndWait(() -> {
            ctx.getSession().login(forklift);
            var view = new TransportView(ctx, TransportView.Mode.PUTAWAY);
            view.refreshData();
            var packageField = fieldLabelled(view, "Package QR");
            var shelfField = fieldLabelled(view, "Shelf code");
            assertNotNull(packageField);
            assertNotNull(shelfField);
            String qr = packages.get(0).qrCode();

            packageField.setText(qr);
            packageField.postActionEvent();
            assertEquals(from.id(), ctx.getPackageDao().findById(packages.get(0).id()).orElseThrow().locationId());

            shelfField.setText(dock.code());
            shelfField.postActionEvent();
            assertEquals(qr, packageField.getText(), "An invalid shelf must preserve the package scan");
            assertEquals(from.id(), ctx.getPackageDao().findById(packages.get(0).id()).orElseThrow().locationId());

            shelfField.setText(shelf.code());
            shelfField.postActionEvent();
            assertEquals("", packageField.getText());
            assertEquals("", shelfField.getText());
            assertEquals(shelf.id(), ctx.getPackageDao().findById(packages.get(0).id()).orElseThrow().locationId());

            ctx.getSession().login(supervisor);
            exchange.enrol(new LocalPutawayExchange.Station(UUID.randomUUID(), UUID.randomUUID()));
            assertTrue(exchange.outgoingAfter(0).isEmpty(), "Moves from before enrolment must stay local");
            ctx.getSession().login(forklift);
            packageField.setText(packages.get(1).qrCode());
            shelfField.setText(shelf.code());
            shelfField.postActionEvent();
            assertEquals("", packageField.getText());
            assertEquals(shelf.id(), ctx.getPackageDao().findById(packages.get(1).id()).orElseThrow().locationId());

            ctx.getSession().login(supervisor);
            var outgoing = exchange.outgoingAfter(0);
            assertEquals(1, outgoing.size());
            assertEquals(packages.get(1).qrCode(), outgoing.get(0).move().packageQr());
            assertEquals(forklift.username(), outgoing.get(0).move().actorUsername());
        });
        AsyncUiRunner.awaitPending();
    }

    @Test
    void putawayShowsTheDuplicateLabelWarningWithoutMovingEitherPackage() throws Exception {
        var station = location(LocationType.OPERATOR_STATION);
        var shelf = location(LocationType.STORAGE);
        var pkg = packagesAt(station).get(0);
        String lower = pkg.qrCode().toLowerCase(Locale.ROOT);
        long duplicate = PackageQrFixture.addLegacyVariant(ctx.getDatabaseManager(), pkg.id(), lower);
        var i18n = ctx.getI18n();
        try {
            for (String language : List.of("en", "hu")) {
                i18n.setLanguage(language);
                SwingUtilities.invokeAndWait(() -> {
                    var view = new TransportView(ctx, TransportView.Mode.PUTAWAY);
                    view.refreshData();
                    var qr = fieldLabelled(view, i18n.t("transport.putaway.package_scan"));
                    var shelfField = fieldLabelled(view, i18n.t("transport.putaway.shelf_scan"));
                    assertNotNull(qr);
                    assertNotNull(shelfField);
                    qr.setText(lower);
                    shelfField.setText(shelf.code());
                    shelfField.postActionEvent();
                    assertTrue(hasLabel(view, i18n.t("scanner.status.ambiguous")));
                    assertEquals(lower, qr.getText());
                    paintDuplicateWarning(view, language);
                });
                AsyncUiRunner.awaitPending();
            }
        } finally {
            i18n.setLanguage("en");
        }
        assertEquals(station.id(), ctx.getPackageDao().findById(pkg.id()).orElseThrow().locationId());
        assertEquals(station.id(), ctx.getPackageDao().findById(duplicate).orElseThrow().locationId());

        var dict = ctx.getDictionaryDao();
        var edited = ctx.getInventoryService().updatePackageDetails(duplicate, dict.findTargetGroups(true).get(0),
                dict.findGarmentTypes(true).get(0), dict.findQualityGrades(true).get(0), dict.findPackageTypes(true).get(0),
                station, pkg.weightKg(), pkg.status(), "Label awaiting verification", managerId);
        assertEquals(lower, edited.qrCode());
        assertEquals("Label awaiting verification", edited.notes());
    }

    @Test
    void stocktakeAndOrderScansRejectACollisionOutsideTheSelectedOrder() {
        var shelf = location(LocationType.STORAGE);
        var dock = location(LocationType.DISPATCH_ZONE);
        var pkg = packagesAt(shelf).get(0);
        String lower = pkg.qrCode().toLowerCase(Locale.ROOT);
        long duplicate = PackageQrFixture.addLegacyVariant(ctx.getDatabaseManager(), pkg.id(), lower);
        var stocktake = ctx.getStocktakeService();
        var session = stocktake.open(null, shelf.id(), "Duplicate labels");
        assertThrows(AmbiguousQrCodeException.class, () -> stocktake.count(session.id(), lower, null, false, null));
        assertTrue(stocktake.counts(session.id()).isEmpty());

        var orders = ctx.getOrderService();
        long customer = ctx.getCustomerDao().findAll(true).get(0).id();
        var order = orders.createOrder(customer, "Duplicate labels", managerId);
        orders.addPackageToOrder(order.id(), pkg.id(), BigDecimal.TEN, managerId);
        orders.markCustomerArrived(order.id());
        assertThrows(AmbiguousQrCodeException.class, () -> ctx.getTransportService()
                .scanAndCollectForOrder(lower, dock.id(), managerId, false));
        assertThrows(AmbiguousQrCodeException.class, () -> orders.scanOrderItemForHandover(order.id(), lower, managerId));
        var line = ctx.getOrderItemDao().findByOrderId(order.id()).get(0);
        assertFalse(line.handoverScanned());
        assertEquals(shelf.id(), ctx.getPackageDao().findById(pkg.id()).orElseThrow().locationId());
        assertEquals(shelf.id(), ctx.getPackageDao().findById(duplicate).orElseThrow().locationId());
    }

    private static boolean hasLabel(Container root, String text) {
        for (Component child : root.getComponents()) {
            if (child instanceof JLabel label && text.equals(label.getText())) return true;
            if (child instanceof Container container && hasLabel(container, text)) return true;
        }
        return false;
    }

    private static void paintDuplicateWarning(TransportView view, String language) {
        String shotDir = System.getProperty("shot.dir");
        if (shotDir == null || GraphicsEnvironment.isHeadless()) return;
        var frame = new JFrame();
        try {
            frame.setContentPane(view);
            frame.setSize(1000, 420);
            frame.addNotify();
            frame.validate();
            var image = new BufferedImage(view.getWidth(), view.getHeight(), BufferedImage.TYPE_INT_RGB);
            var graphics = image.createGraphics();
            try {
                view.printAll(graphics);
            } finally {
                graphics.dispose();
            }
            ImageIO.write(image, "png", Path.of(shotDir, "putaway-duplicate-qr-" + language + ".png").toFile());
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        } finally {
            frame.dispose();
        }
    }

    private static JTextField fieldLabelled(Container root, String text) {
        for (Component child : root.getComponents()) {
            if (child instanceof JLabel label && label.getText().equals(text)
                    && label.getLabelFor() instanceof JTextField field) {
                return field;
            }
            if (child instanceof Container container) {
                JTextField field = fieldLabelled(container, text);
                if (field != null) {
                    return field;
                }
            }
        }
        return null;
    }

    @Test
    void stagingNeverCarriesASelectionIntoAnotherOrderAssignment() throws Exception {
        var packages = packagesAt(location(LocationType.STORAGE));
        var orders = ctx.getOrderService();
        long customer = ctx.getCustomerDao().findAll(true).get(0).id();
        var leaving = orders.createOrder(customer, "Selected order", managerId);
        var staying = orders.createOrder(customer, "Still assigned", managerId);
        orders.addPackageToOrder(leaving.id(), packages.get(0).id(), BigDecimal.TEN, managerId);
        orders.addPackageToOrder(staying.id(), packages.get(1).id(), BigDecimal.TEN, managerId);
        var viewRef = new AtomicReference<TransportView>();
        var tableRef = new AtomicReference<JTable>();
        SwingUtilities.invokeAndWait(() -> {
            var view = new TransportView(ctx, TransportView.Mode.STAGING);
            viewRef.set(view);
            view.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> {
            var view = viewRef.get();
            var table = tableContaining(view, 2, packages.get(0).qrCode());
            tableRef.set(table);
            table.getRowSorter().toggleSortOrder(2);
            select(table, 2, packages.get(0).qrCode());
            select(table, 2, packages.get(1).qrCode());

            orders.cancelOrder(leaving.id(), managerId);
            var replacement = orders.createOrder(customer, "New assignment", managerId);
            orders.addPackageToOrder(replacement.id(), packages.get(0).id(), BigDecimal.TEN, managerId);
            view.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() ->
                assertEquals(List.of(packages.get(1).qrCode()), selectedText(tableRef.get(), 2)));
    }

    @Test
    void sortingRetainsTheSelectedStoppageAndTheOperatorsColumnWidth() throws Exception {
        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (var statement = conn.createStatement()) {
                statement.executeUpdate("DELETE FROM downtime_events");
            }
        });
        BusinessClock.useForTesting(Clock.fixed(Instant.parse("2030-01-15T17:00:00Z"), BusinessClock.ZONE));
        try {
            var date = BusinessClock.today();
            var downtime = ctx.getDowntimeService();
            long reason = downtime.reasons(true).get(0).id();
            long first = downtime.log(null, null, null, date.atTime(8, 0), date.atTime(8, 15), reason, "First stoppage");
            downtime.log(null, null, null, date.atTime(9, 0), date.atTime(9, 15), reason, "Another stoppage");
            var viewRef = new AtomicReference<SortingView>();
            var tableRef = new AtomicReference<JTable>();
            SwingUtilities.invokeAndWait(() -> viewRef.set(new SortingView(ctx)));
            AsyncUiRunner.awaitPending();
            SwingUtilities.invokeAndWait(() -> {
                var view = viewRef.get();
                var table = tableContaining(view, 10, "First stoppage");
                tableRef.set(table);
                if (table.getRowSorter() != null) table.getRowSorter().toggleSortOrder(10);
                select(table, 10, "First stoppage");
                table.getColumnModel().getColumn(10).setPreferredWidth(241);

                view.refreshData();
            });
            AsyncUiRunner.awaitPending();
            SwingUtilities.invokeAndWait(() -> {
                var table = tableRef.get();
                assertEquals(List.of("First stoppage"), selectedText(table, 10));
                assertEquals(241, table.getColumnModel().getColumn(10).getPreferredWidth());

                ctx.getDatabaseManager().runInTransaction(conn -> {
                    try (var statement = conn.prepareStatement("DELETE FROM downtime_events WHERE id = ?")) {
                        statement.setLong(1, first);
                        statement.executeUpdate();
                    }
                });
                viewRef.get().refreshData();
            });
            AsyncUiRunner.awaitPending();
            SwingUtilities.invokeAndWait(() -> assertEquals(List.of(), selectedText(tableRef.get(), 10)));
        } finally {
            AsyncUiRunner.awaitPending();
            BusinessClock.resetForTesting();
        }
    }

    private WarehouseLocation location(LocationType type) {
        return ctx.getLocationDao().findByType(type, true).get(0);
    }

    private List<InventoryPackage> packagesAt(WarehouseLocation location) {
        var dict = ctx.getDictionaryDao();
        return ctx.getInventoryService().createPackages(
                dict.findTargetGroups(true).get(0), dict.findGarmentTypes(true).get(0),
                dict.findQualityGrades(true).get(0), dict.findPackageTypes(true).get(0),
                location, BigDecimal.TEN, 2, "Refresh fixture", null, managerId);
    }

    private static JTable tableContaining(Container container, int column, String text) {
        List<JTable> tables = new ArrayList<>();
        collectTables(container, tables);
        JTable matched = tables.stream().filter(t -> matchingRow(t, column, text) >= 0).findFirst().orElse(null);
        assertNotNull(matched, "No table contains " + text);
        return matched;
    }

    private static void collectTables(Container root, List<JTable> tables) {
        for (Component child : root.getComponents()) {
            if (child instanceof JTable table) tables.add(table);
            else if (child instanceof Container container) collectTables(container, tables);
        }
    }

    private static int matchingRow(JTable table, int column, String text) {
        if (column < table.getColumnCount()) {
            for (int row = 0; row < table.getRowCount(); row++) {
                if (String.valueOf(table.getValueAt(row, column)).contains(text)) return row;
            }
        }
        return -1;
    }

    private static void select(JTable table, int column, String text) {
        int row = matchingRow(table, column, text);
        assertTrue(row >= 0, "Missing row for " + text);
        table.addRowSelectionInterval(row, row);
    }

    private static List<String> selectedText(JTable table, int column) {
        return Arrays.stream(table.getSelectedRows()).mapToObj(row -> table.getValueAt(row, column).toString()).toList();
    }
}
