package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.ChangeLogDao;
import hu.due.rewear.dao.DaoDateUtil;
import hu.due.rewear.dao.OrderDemandDao.Product;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderStatus;
import hu.due.rewear.model.PackageFilter;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.Stocktake;
import hu.due.rewear.model.User;
import hu.due.rewear.model.WarehouseLocation;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that warehouse read-then-write operations reserve the SQLite writer before reading
 * decision state, wait for an overlapping writer to commit, and act on the committed state
 * without leaving partial writes, duplicate notices, or stray outbox entries.
 */
class ConcurrentWarehouseWritesTest {

    @TempDir
    Path tempDir;

    private DatabaseManager db;
    private AppContext ctx;
    private OrderService orders;
    private TransportService transport;
    private StocktakeService stocktake;
    private InventoryService inventory;
    private User manager;
    private User driver;
    private WarehouseLocation dock;
    private WarehouseLocation shelfA;
    private WarehouseLocation shelfB;

    @BeforeEach
    void setUp() {
        db = new DatabaseManager(tempDir.resolve("concurrent-warehouse.db"));
        AppPreferences prefs = new AppPreferences(tempDir.resolve("app.properties"));
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(db, prefs, i18n);
        orders = ctx.getOrderService();
        transport = ctx.getTransportService();
        stocktake = ctx.getStocktakeService();
        inventory = ctx.getInventoryService();
        manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        driver = ctx.getUserDao().findByUsername("forklift2").orElseThrow();
        ctx.getSession().login(manager);
        dock = ctx.getLocationDao().findByType(LocationType.DISPATCH_ZONE, true).get(0);
        List<WarehouseLocation> shelves = ctx.getLocationDao().findByType(LocationType.STORAGE, true);
        shelfA = shelves.get(0);
        shelfB = shelves.get(1);
    }

    @Test
    void allocationWaitsForConcurrentCancellationAndLeavesNoPartialState() throws Exception {
        InventoryPackage candidate = findInStockOnShelf(shelfA);
        long buyerId = ctx.getCustomerDao().findBuyers(true).get(0).id();
        Order order = orders.createScheduledOrder(buyerId, "EUR", BusinessClock.today().plusDays(1), manager.id());
        Product product = new Product(candidate.targetGroupId(), candidate.garmentTypeId(),
                candidate.qualityGradeId(), candidate.packageTypeId());
        orders.setRequestedProduct(order.id(), product, 1);
        orders.assignForkliftAndDock(order.id(), driver.id(), dock.id());

        int driverNoticesBefore = ctx.getNotificationService().countUnread(driver.id());
        long sequenceBefore = ctx.getChangeLogDao().latestSequence();

        var refusal = runWhileWriterHoldsLock(
                conn -> cancelOrderRow(conn, order.id()),
                () -> orders.allocateRequestedProducts(order.id(), manager.id()),
                IllegalStateException.class);

        assertEquals("Only scheduled draft orders can be allocated.", refusal.getMessage());
        assertEquals(OrderStatus.CANCELLED, ctx.getOrderDao().findById(order.id()).orElseThrow().status());
        assertTrue(ctx.getOrderItemDao().findByOrderId(order.id()).isEmpty());
        assertEquals(PackageStatus.IN_STOCK, ctx.getPackageDao().findById(candidate.id()).orElseThrow().status());
        assertEquals(driverNoticesBefore, ctx.getNotificationService().countUnread(driver.id()));

        List<ChangeLogDao.Change> changes = ctx.getChangeLogDao().since(sequenceBefore, 100);
        assertEquals(1, changes.size(), "Only the committed cancellation update should appear in the outbox");
        assertEquals("orders", changes.get(0).tableName());
        assertEquals(order.id(), changes.get(0).rowId());
        assertEquals(ChangeLogDao.Operation.UPDATE, changes.get(0).operation());
    }

    @Test
    void readOnlyViewsRemainAccessibleWhileAnotherWriterHoldsLock() throws Exception {
        InventoryPackage candidate = findInStockOnShelf(shelfA);
        long buyerId = ctx.getCustomerDao().findBuyers(true).get(0).id();
        Order order = orders.createScheduledOrder(buyerId, "EUR", BusinessClock.today().plusDays(1), manager.id());
        Product product = new Product(candidate.targetGroupId(), candidate.garmentTypeId(),
                candidate.qualityGradeId(), candidate.packageTypeId());
        orders.setRequestedProduct(order.id(), product, 1);

        var executor = Executors.newSingleThreadExecutor();
        try (Connection writer = db.getConnection()) {
            writer.setAutoCommit(false);
            cancelOrderRow(writer, order.id());

            Future<List<OrderService.Availability>> availability =
                    executor.submit(() -> orders.checkAvailability(order.id()));
            Future<Boolean> openSessionPresent =
                    executor.submit(() -> stocktake.openSession().isPresent());
            Future<List<TransportService.StagingTask>> stagingTasks =
                    executor.submit(() -> transport.findOrderStagingTasks());

            List<OrderService.Availability> lines = availability.get(1, TimeUnit.SECONDS);
            assertEquals(1, lines.size());
            assertEquals(0, lines.get(0).shortage());
            assertFalse(openSessionPresent.get(1, TimeUnit.SECONDS));
            assertTrue(stagingTasks.get(1, TimeUnit.SECONDS).size() >= 0);

            writer.rollback();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void stagingScanWaitsForConcurrentOrderCancellationAndLeavesNoPartialState() throws Exception {
        InventoryPackage candidate = findInStockOnShelf(shelfA);
        Order order = createAllocatedScheduledOrder(candidate);
        int managerNoticesBefore = ctx.getNotificationService().countUnread(manager.id());
        long sequenceBefore = ctx.getChangeLogDao().latestSequence();

        var refusal = runWhileWriterHoldsLock(
                conn -> {
                    cancelOrderRow(conn, order.id());
                    updatePackageStatusRow(conn, candidate.id(), PackageStatus.IN_STOCK);
                },
                () -> transport.scanAndCollectForOrder(candidate.qrCode(), dock.id(), driver.id(), true),
                IllegalArgumentException.class);

        assertTrue(refusal.getMessage().contains("must match one eligible open order"));
        InventoryPackage after = ctx.getPackageDao().findById(candidate.id()).orElseThrow();
        assertEquals(PackageStatus.IN_STOCK, after.status());
        assertEquals(shelfA.id(), after.locationId());
        assertEquals(OrderStatus.CANCELLED, ctx.getOrderDao().findById(order.id()).orElseThrow().status());
        assertEquals(managerNoticesBefore, ctx.getNotificationService().countUnread(manager.id()));

        List<ChangeLogDao.Change> changes = ctx.getChangeLogDao().since(sequenceBefore, 100);
        assertTrue(changes.stream().noneMatch(c -> c.tableName().equals("stock_movements")),
                "Rejected staging must not write a stock movement");
    }

    @Test
    void batchStagingWaitsForConcurrentOrderCancellation() throws Exception {
        InventoryPackage candidate = findInStockOnShelf(shelfA);
        Order order = createAllocatedScheduledOrder(candidate);
        int managerNoticesBefore = ctx.getNotificationService().countUnread(manager.id());

        var refusal = runWhileWriterHoldsLock(
                conn -> {
                    cancelOrderRow(conn, order.id());
                    updatePackageStatusRow(conn, candidate.id(), PackageStatus.IN_STOCK);
                },
                () -> transport.stageToDispatchZone(List.of(candidate.id()), dock.id(), driver.id(), true),
                IllegalArgumentException.class);

        assertTrue(refusal.getMessage().contains("must match one eligible open order"));
        InventoryPackage after = ctx.getPackageDao().findById(candidate.id()).orElseThrow();
        assertEquals(PackageStatus.IN_STOCK, after.status());
        assertEquals(shelfA.id(), after.locationId());
        assertEquals(managerNoticesBefore, ctx.getNotificationService().countUnread(manager.id()));
    }

    @Test
    void stocktakeCloseWaitsForConcurrentReservationAndSkipsStaleCorrection() throws Exception {
        InventoryPackage stray = findInStockOnShelf(shelfB);
        Stocktake.Session session = stocktake.open(null, shelfA.id(), "Concurrency check");
        Stocktake.Count count = stocktake.count(session.id(), stray.qrCode(), null, false, null);
        assertEquals(Stocktake.Outcome.MISPLACED, count.outcome());

        StocktakeService.Applied applied = runSuccessWhileWriterHoldsLock(
                conn -> updatePackageStatusRow(conn, stray.id(), PackageStatus.RESERVED),
                () -> stocktake.close(session.id()));

        assertEquals(0, applied.relocated());
        assertEquals(1, applied.skipped());
        InventoryPackage after = ctx.getPackageDao().findById(stray.id()).orElseThrow();
        assertEquals(PackageStatus.RESERVED, after.status());
        assertEquals(shelfB.id(), after.locationId(), "Stale relocation must not overwrite the concurrent reservation");
        assertEquals(Stocktake.Status.CLOSED, stocktake.findSession(session.id()).orElseThrow().status());
        assertTrue(ctx.getMovementDao().findByPackageId(stray.id()).stream()
                .anyMatch(m -> m.note() != null && m.note().contains("not applied, the package is now RESERVED")));
    }

    @Test
    void stocktakeOpenCountAndQuarantineDecisionWaitForConcurrentWriter() throws Exception {
        // 1. open() waits for another connection inserting an open session
        var openRefusal = runWhileWriterHoldsLock(
                conn -> insertOpenStocktakeRow(conn, manager.id()),
                () -> stocktake.open(null, shelfA.id(), "Second session"),
                IllegalStateException.class);
        assertEquals("Another stocktake is already open. Close it first.", openRefusal.getMessage());

        long openId = stocktake.openSession().orElseThrow().id();
        InventoryPackage pkg = findInStockOnShelf(shelfA);

        // 2. count() waits for a concurrent session close
        var countRefusal = runWhileWriterHoldsLock(
                conn -> closeStocktakeRow(conn, openId, manager.id()),
                () -> stocktake.count(openId, pkg.qrCode(), pkg.weightKg(), false, null),
                IllegalStateException.class);
        assertEquals("This stocktake is already closed.", countRefusal.getMessage());

        // 3. returnToStock() waits for a concurrent write-off of a quarantined package
        Stocktake.Session damageSession = stocktake.open(null, shelfA.id(), "Damage check");
        stocktake.count(damageSession.id(), pkg.qrCode(), null, true, "Torn");
        stocktake.close(damageSession.id());
        assertEquals(PackageStatus.QUARANTINED, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status());

        var releaseRefusal = runWhileWriterHoldsLock(
                conn -> updatePackageStatusRow(conn, pkg.id(), PackageStatus.DISCARDED),
                () -> {
                    stocktake.returnToStock(pkg.id(), "Mistakenly held");
                    return null;
                },
                IllegalStateException.class);
        assertEquals("Only a quarantined package can be released or written off.", releaseRefusal.getMessage());
        assertEquals(PackageStatus.DISCARDED, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status());
    }

    @Test
    void inventoryRelocateDiscardAndEditWaitForConcurrentStatusChange() throws Exception {
        var dict = ctx.getDictionaryDao();
        var tg = dict.findTargetGroups(true).get(0);
        var gt = dict.findGarmentTypes(true).get(0);
        var qg = dict.findQualityGrades(true).get(0);
        var pt = dict.findPackageTypes(true).get(0);
        List<InventoryPackage> shelfStock = inventory.createPackages(
                tg, gt, qg, pt, shelfA, new java.math.BigDecimal("12.0"), 4, null, null, manager.id());

        InventoryPackage p1 = shelfStock.get(0);
        var relocateRefusal = runWhileWriterHoldsLock(
                conn -> updatePackageStatusRow(conn, p1.id(), PackageStatus.DISCARDED),
                () -> inventory.relocatePackage(p1.id(), shelfB.id(), "Move", manager.id()),
                IllegalStateException.class);
        assertEquals("Cannot relocate package with status: DISCARDED", relocateRefusal.getMessage());
        assertEquals(shelfA.id(), ctx.getPackageDao().findById(p1.id()).orElseThrow().locationId());

        InventoryPackage p2 = shelfStock.get(1);
        var batchRelocateRefusal = runWhileWriterHoldsLock(
                conn -> updatePackageStatusRow(conn, p2.id(), PackageStatus.SHIPPED),
                () -> inventory.relocatePackages(List.of(p2.id()), shelfB.id(), "Bulk move", manager.id()),
                IllegalStateException.class);
        assertTrue(batchRelocateRefusal.getMessage().contains("SHIPPED"));
        assertEquals(shelfA.id(), ctx.getPackageDao().findById(p2.id()).orElseThrow().locationId());

        InventoryPackage p3 = shelfStock.get(2);
        var discardRefusal = runWhileWriterHoldsLock(
                conn -> updatePackageStatusRow(conn, p3.id(), PackageStatus.RESERVED),
                () -> inventory.discardPackage(p3.id(), "Damaged", manager.id()),
                IllegalStateException.class);
        assertEquals("Release the package from its order before discarding it.", discardRefusal.getMessage());
        assertEquals(PackageStatus.RESERVED, ctx.getPackageDao().findById(p3.id()).orElseThrow().status());

        InventoryPackage p4 = shelfStock.get(3);
        runWhileWriterHoldsLock(
                conn -> updatePackageStatusRow(conn, p4.id(), PackageStatus.RESERVED),
                () -> inventory.updatePackageDetails(p4.id(), tg, gt, qg, pt, shelfB, p4.weightKg(),
                        PackageStatus.IN_STOCK, "Edit", manager.id()),
                IllegalStateException.class);
        assertEquals(shelfA.id(), ctx.getPackageDao().findById(p4.id()).orElseThrow().locationId());
        assertEquals(PackageStatus.RESERVED, ctx.getPackageDao().findById(p4.id()).orElseThrow().status());
    }

    @Test
    void orderMutationsWaitForConcurrentCancellation() throws Exception {
        List<InventoryPackage> shelfStock = ctx.getPackageDao().findByFilter(PackageFilter.empty()).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK && p.locationId() == shelfA.id())
                .toList();
        InventoryPackage p1 = shelfStock.get(0);
        InventoryPackage p2 = shelfStock.get(1);
        long buyerId = ctx.getCustomerDao().findBuyers(true).get(0).id();

        // 1. addPackageToOrder waits for concurrent cancellation
        Order openOrder = orders.createOrder(buyerId, "EUR", null, manager.id());
        var addRefusal = runWhileWriterHoldsLock(
                conn -> cancelOrderRow(conn, openOrder.id()),
                () -> orders.addPackageToOrder(openOrder.id(), p1.id(), null, manager.id()),
                IllegalStateException.class);
        assertEquals("Cannot add packages to order in status: CANCELLED", addRefusal.getMessage());
        assertEquals(PackageStatus.IN_STOCK, ctx.getPackageDao().findById(p1.id()).orElseThrow().status());

        // 2. startPacking waits for concurrent cancellation and does not restore CANCELLED -> PACKING
        Order draftWithItem = orders.createOrder(buyerId, "EUR", null, manager.id());
        orders.addPackageToOrder(draftWithItem.id(), p2.id(), null, manager.id());
        var packingRefusal = runWhileWriterHoldsLock(
                conn -> {
                    cancelOrderRow(conn, draftWithItem.id());
                    updatePackageStatusRow(conn, p2.id(), PackageStatus.IN_STOCK);
                },
                () -> orders.startPacking(draftWithItem.id()),
                IllegalStateException.class);
        assertEquals("Only DRAFT orders can transition to PACKING.", packingRefusal.getMessage());
        assertEquals(OrderStatus.CANCELLED, ctx.getOrderDao().findById(draftWithItem.id()).orElseThrow().status());
        assertEquals(PackageStatus.IN_STOCK, ctx.getPackageDao().findById(p2.id()).orElseThrow().status());

        // 3. setRequestedProduct waits for concurrent cancellation
        Order scheduled = orders.createScheduledOrder(buyerId, "EUR", BusinessClock.today().plusDays(2), manager.id());
        Product product = new Product(p1.targetGroupId(), p1.garmentTypeId(),
                p1.qualityGradeId(), p1.packageTypeId());
        var demandRefusal = runWhileWriterHoldsLock(
                conn -> cancelOrderRow(conn, scheduled.id()),
                () -> {
                    orders.setRequestedProduct(scheduled.id(), product, 1);
                    return null;
                },
                IllegalStateException.class);
        assertEquals("Products can be edited on a scheduled draft before allocation.", demandRefusal.getMessage());
    }

    // ---- helpers ---------------------------------------------------------------------------

    private InventoryPackage findInStockOnShelf(WarehouseLocation shelf) {
        return ctx.getPackageDao().findByFilter(PackageFilter.empty()).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK && p.locationId() == shelf.id())
                .findFirst().orElseThrow();
    }

    private Order createAllocatedScheduledOrder(InventoryPackage candidate) {
        long buyerId = ctx.getCustomerDao().findBuyers(true).get(0).id();
        Order order = orders.createScheduledOrder(buyerId, "EUR", BusinessClock.today().plusDays(1), manager.id());
        Product product = new Product(candidate.targetGroupId(), candidate.garmentTypeId(),
                candidate.qualityGradeId(), candidate.packageTypeId());
        orders.setRequestedProduct(order.id(), product, 1);
        orders.assignForkliftAndDock(order.id(), driver.id(), dock.id());
        return orders.allocateRequestedProducts(order.id(), manager.id());
    }

    private <E extends Throwable> E runWhileWriterHoldsLock(DatabaseManager.SqlConsumer pendingWrite,
                                                            Callable<?> contender,
                                                            Class<E> expectedCause) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (Connection writer = db.getConnection()) {
            writer.setAutoCommit(false);
            pendingWrite.accept(writer);

            CountDownLatch started = new CountDownLatch(1);
            Future<?> future = executor.submit(() -> {
                started.countDown();
                return contender.call();
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> future.get(200, TimeUnit.MILLISECONDS),
                    "Operation should wait for the writer lock instead of failing immediately with SQLITE_BUSY");
            writer.commit();

            ExecutionException failure = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
            return assertInstanceOf(expectedCause, failure.getCause());
        } finally {
            executor.shutdownNow();
        }
    }

    private <T> T runSuccessWhileWriterHoldsLock(DatabaseManager.SqlConsumer pendingWrite,
                                                 Callable<T> contender) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (Connection writer = db.getConnection()) {
            writer.setAutoCommit(false);
            pendingWrite.accept(writer);

            CountDownLatch started = new CountDownLatch(1);
            Future<T> future = executor.submit(() -> {
                started.countDown();
                return contender.call();
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> future.get(200, TimeUnit.MILLISECONDS),
                    "Operation should wait for the writer lock instead of failing immediately with SQLITE_BUSY");
            writer.commit();

            return future.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    private static void cancelOrderRow(Connection conn, long orderId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE orders SET status = 'CANCELLED', shipped_at = NULL, customer_arrived_at = NULL WHERE id = ?")) {
            ps.setLong(1, orderId);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private static void updatePackageStatusRow(Connection conn, long packageId, PackageStatus status)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE inventory_packages SET status = ?, updated_at = ? WHERE id = ?")) {
            ps.setString(1, status.name());
            ps.setString(2, DaoDateUtil.format(BusinessClock.now()));
            ps.setLong(3, packageId);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private static void insertOpenStocktakeRow(Connection conn, long userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO stocktake_sessions (scope_zone, scope_location_id, status, note, started_by, started_at)
                VALUES (NULL, NULL, 'OPEN', 'Concurrent session', ?, ?)
                """)) {
            ps.setLong(1, userId);
            ps.setString(2, DaoDateUtil.format(BusinessClock.now()));
            assertEquals(1, ps.executeUpdate());
        }
    }

    private static void closeStocktakeRow(Connection conn, long sessionId, long userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE stocktake_sessions SET status = 'CLOSED', closed_by = ?, closed_at = ? WHERE id = ?")) {
            ps.setLong(1, userId);
            ps.setString(2, DaoDateUtil.format(BusinessClock.now()));
            ps.setLong(3, sessionId);
            assertEquals(1, ps.executeUpdate());
        }
    }
}
