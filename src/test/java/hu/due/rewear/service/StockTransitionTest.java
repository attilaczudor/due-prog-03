package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderStatus;
import hu.due.rewear.model.PackageFilter;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.Stocktake.Session;
import hu.due.rewear.model.WarehouseLocation;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A package travels between orders, the stocktake and the shelves, and no step may undo another that happened
 * in between.
 *
 * <p>Pass 33's audit found three ways one did: a shipped order cancelled back onto the shelves while its
 * invoice stayed issued, a stocktake applying a correction counted before the package shipped, and an order
 * releasing a package the stocktake had set aside. Every status write on these paths now names the status it
 * expects, and these tests hold each one.
 */
class StockTransitionTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;
    private OrderService orders;
    private long userId;

    @BeforeEach
    void setUp() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(tempDir.resolve("transitions.db")),
                new AppPreferences(tempDir.resolve("app.properties")), i18n);
        orders = ctx.getOrderService();
        var manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);
        userId = manager.id();
    }

    // ---------------------------------------------------------------- orders

    @Test
    void aShippedOrderWithAnInvoiceCannotBeReopenedOrCancelled() {
        Order order = shippedUnscheduledOrder();
        ctx.getInvoiceService().saveReviewedOrder(ctx.getInvoiceService().reviewOrder(order.id()), null, userId);

        assertThrows(IllegalStateException.class,
                () -> orders.changeOrderStatus(order.id(), OrderStatus.PACKING, userId),
                "An issued invoice says the goods left; the order cannot say otherwise");
        assertThrows(IllegalStateException.class,
                () -> orders.changeOrderStatus(order.id(), OrderStatus.CANCELLED, userId));
        assertEquals(PackageStatus.SHIPPED, packageOf(order).status());
    }

    @Test
    void aShippedOrderIsReopenedBeforeItIsCancelledSoNothingOnTheLorryGoesBackOnSale() {
        Order order = shippedUnscheduledOrder();

        assertThrows(IllegalStateException.class,
                () -> orders.changeOrderStatus(order.id(), OrderStatus.CANCELLED, userId));
        assertEquals(PackageStatus.SHIPPED, packageOf(order).status());

        orders.changeOrderStatus(order.id(), OrderStatus.PACKING, userId);
        orders.changeOrderStatus(order.id(), OrderStatus.CANCELLED, userId);
        assertEquals(PackageStatus.IN_STOCK, packageOf(order).status(), "Reopened, then cancelled: back on sale");
    }

    @Test
    void cancellingAnOrderLeavesAPackageTheStocktakeSetAsideWhereItIs() {
        Order order = draftOrderWithOnePackage();
        InventoryPackage held = packageOf(order);
        quarantine(held.id());

        orders.cancelOrder(order.id(), userId);

        assertEquals(PackageStatus.QUARANTINED, packageOf(order).status(),
                "Somebody still has to decide about a damaged package; cancelling an order is not that decision");
    }

    @Test
    void removingALineDoesNotReleaseAPackageTheStocktakeSetAside() {
        Order order = draftOrderWithOnePackage();
        InventoryPackage held = packageOf(order);
        quarantine(held.id());

        orders.removeItemFromOrder(order.id(), ctx.getOrderItemDao().findByOrderId(order.id()).get(0).id(), userId);

        assertEquals(PackageStatus.QUARANTINED, ctx.getPackageDao().findById(held.id()).orElseThrow().status());
        assertTrue(ctx.getOrderItemDao().findByOrderId(order.id()).isEmpty());
    }

    @Test
    void aPackageNoLongerInStockCannotBeReserved() {
        Order order = orders.createOrder(ctx.getCustomerDao().findBuyers(true).get(0).id(), "EUR", null, userId);
        InventoryPackage pkg = anyInStock();
        quarantine(pkg.id());

        assertThrows(IllegalStateException.class,
                () -> orders.addPackageToOrder(order.id(), pkg.id(), BigDecimal.TEN, userId));
        assertEquals(PackageStatus.QUARANTINED, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status());
    }

    @Test
    void standalonePutawayRejectsABatchWithReservedOrQuarantinedStock() {
        var queue = ctx.getTransportService().findPutawayQueue();
        var eligible = queue.get(0);
        var held = queue.get(1);
        var shelf = ctx.getLocationDao().findByType(LocationType.STORAGE, true).get(0);
        var selected = List.of(eligible.id(), held.id());

        for (var status : List.of(PackageStatus.RESERVED, PackageStatus.QUARANTINED)) {
            ctx.getDatabaseManager().runInTransaction(conn ->
                    ctx.getPackageDao().updateStatus(conn, held.id(), status, BusinessClock.now()));
            assertThrows(IllegalStateException.class,
                    () -> ctx.getLocalPutawayExchange().putawaySelected(selected, shelf.id()));
            assertEquals(eligible.locationId(), ctx.getPackageDao().findById(eligible.id()).orElseThrow().locationId());
            assertEquals(held.locationId(), ctx.getPackageDao().findById(held.id()).orElseThrow().locationId());
        }
        assertEquals(1, ctx.getLocalPutawayExchange().putawaySelected(List.of(eligible.id()), shelf.id()));
        assertEquals(shelf.id(), ctx.getPackageDao().findById(eligible.id()).orElseThrow().locationId());
    }

    @Test
    void directPutawayCannotMoveStockThatIsAlreadyShelved() {
        var pkg = anyInStock();
        var otherShelf = ctx.getLocationDao().findByType(LocationType.STORAGE, true).stream()
                .filter(location -> location.id() != pkg.locationId()).findFirst().orElseThrow();

        assertThrows(IllegalStateException.class,
                () -> ctx.getTransportService().putawayToStorage(List.of(pkg.id()), otherShelf.id(), userId));
        assertEquals(pkg.locationId(), ctx.getPackageDao().findById(pkg.id()).orElseThrow().locationId());
    }

    @Test
    void putawayHidesAndRejectsStockAtAnInactiveOperatorStation() {
        var queue = ctx.getTransportService().findPutawayQueue();
        var pkg = queue.get(0);
        var shelf = ctx.getLocationDao().findByType(LocationType.STORAGE, true).get(0);
        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (var update = conn.prepareStatement("UPDATE warehouse_locations SET active = 0 WHERE id = ?")) {
                update.setLong(1, pkg.locationId());
                update.executeUpdate();
            }
        });

        var remaining = queue.stream()
                .filter(p -> p.locationId() != pkg.locationId()).map(InventoryPackage::id).toList();
        assertEquals(remaining, ctx.getTransportService().findPutawayQueue().stream().map(InventoryPackage::id).toList());
        assertEquals(remaining.size(), ctx.getPackageDao().countPutawayQueue());
        assertThrows(IllegalStateException.class,
                () -> ctx.getLocalPutawayExchange().putawaySelected(List.of(pkg.id()), shelf.id()));
        assertEquals(pkg.locationId(), ctx.getPackageDao().findById(pkg.id()).orElseThrow().locationId());
    }

    // ---------------------------------------------------------------- the stocktake

    @Test
    void aDamagedCountIsNotAppliedToAPackageThatShippedBeforeTheStocktakeClosed() {
        InventoryPackage pkg = anyInStock();
        StocktakeService stocktake = ctx.getStocktakeService();
        Session session = stocktake.open(null, null, "Whole warehouse");
        stocktake.count(session.id(), pkg.qrCode(), pkg.weightKg(), true, "torn");

        Order order = orders.createOrder(ctx.getCustomerDao().findBuyers(true).get(0).id(), "EUR", null, userId);
        orders.addPackageToOrder(order.id(), pkg.id(), BigDecimal.TEN, userId);
        orders.shipOrder(order.id(), userId);

        var applied = stocktake.close(session.id());

        assertEquals(PackageStatus.SHIPPED, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status(),
                "A package on a lorry cannot be quarantined in the warehouse");
        assertEquals(0, applied.quarantined());
        assertEquals(1, applied.skipped());
        assertTrue(ctx.getMovementDao().findByPackageId(pkg.id()).stream()
                        .anyMatch(m -> String.valueOf(m.note()).contains("not applied")),
                "A skipped correction is written where a person will see it");
    }

    @Test
    void aReweighIsNotAppliedToAPackageAnOrderHasReservedSinceTheCount() {
        InventoryPackage pkg = anyInStock();
        StocktakeService stocktake = ctx.getStocktakeService();
        Session session = stocktake.open(null, null, "Whole warehouse");
        BigDecimal lighter = pkg.weightKg().subtract(new BigDecimal("1.000"));
        stocktake.count(session.id(), pkg.qrCode(), lighter, false, null);

        Order order = orders.createOrder(ctx.getCustomerDao().findBuyers(true).get(0).id(), "EUR", null, userId);
        orders.addPackageToOrder(order.id(), pkg.id(), BigDecimal.TEN, userId);

        var applied = stocktake.close(session.id());

        assertEquals(0, applied.reweighed());
        assertEquals(0, pkg.weightKg().compareTo(ctx.getPackageDao().findById(pkg.id()).orElseThrow().weightKg()),
                "The order priced this package by its weight; the stocktake may not change it underneath");
    }

    // ---------------------------------------------------------------- helpers

    private InventoryPackage anyInStock() {
        List<WarehouseLocation> shelves = ctx.getLocationDao().findByType(LocationType.STORAGE, true);
        return ctx.getPackageDao().findByFilter(PackageFilter.empty()).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK)
                .filter(p -> shelves.stream().anyMatch(s -> s.id() == p.locationId()))
                .filter(p -> p.weightKg().compareTo(new BigDecimal("2")) > 0)
                .findFirst().orElseThrow();
    }

    private Order draftOrderWithOnePackage() {
        Order order = orders.createOrder(ctx.getCustomerDao().findBuyers(true).get(0).id(), "EUR", null, userId);
        orders.addPackageToOrder(order.id(), anyInStock().id(), BigDecimal.TEN, userId);
        return order;
    }

    private Order shippedUnscheduledOrder() {
        Order order = draftOrderWithOnePackage();
        orders.shipOrder(order.id(), userId);
        return order;
    }

    private InventoryPackage packageOf(Order order) {
        long packageId = ctx.getOrderItemDao().findByOrderId(order.id()).get(0).packageId();
        return ctx.getPackageDao().findById(packageId).orElseThrow();
    }

    private void quarantine(long packageId) {
        ctx.getDatabaseManager().runInTransaction(conn ->
                ctx.getPackageDao().updateStatus(conn, packageId, PackageStatus.QUARANTINED, BusinessClock.now()));
    }
}
