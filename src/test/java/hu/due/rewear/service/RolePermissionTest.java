package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderItem;
import hu.due.rewear.model.OrderStatus;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
import hu.due.rewear.model.WarehouseLocation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RolePermissionTest {

    @TempDir
    Path temp;

    private AppContext ctx;

    @BeforeEach
    void setUp() throws Exception {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(temp.resolve("roles.db")),
                new AppPreferences(temp.resolve("roles.properties")), i18n);
    }

    private User signIn(RoleCode role) {
        User user = ctx.getUserDao().findAll().stream()
                .filter(u -> u.active() && u.roleCode() == role).findFirst().orElseThrow();
        ctx.getSession().login(user);
        return user;
    }

    private static void refused(String key, org.junit.jupiter.api.function.Executable action) {
        IllegalStateException error = assertThrows(IllegalStateException.class, action);
        assertEquals(key, ((LocalizedError) error).messageKey());
    }

    private Order order(OrderStatus status) {
        return ctx.getOrderDao().findAll().stream().filter(o -> o.status() == status).findFirst().orElseThrow();
    }

    @Test
    void priceCurrencyCancelAndReopenBelongToManagement() {
        Order packing = order(OrderStatus.PACKING);
        OrderItem line = ctx.getOrderItemDao().findByOrderId(packing.id()).get(0);
        Order shipped = order(OrderStatus.SHIPPED);
        OrderService orders = ctx.getOrderService();
        for (RoleCode role : List.of(RoleCode.OPERATOR, RoleCode.DELIVERY_DRIVER, RoleCode.SHIFT_LEAD)) {
            long id = signIn(role).id();
            refused("error.permission.order_terms",
                    () -> orders.updateOrderItemPrice(packing.id(), line.id(), BigDecimal.ONE));
            refused("error.permission.order_terms", () -> orders.changeOrderCurrency(packing.id(), "HUF"));
            refused("error.permission.order_terms",
                    () -> orders.changeOrderStatus(packing.id(), OrderStatus.CANCELLED, id));
            refused("error.permission.order_terms",
                    () -> orders.changeOrderStatus(shipped.id(), OrderStatus.PACKING, id));
        }
        signIn(RoleCode.MANAGER);
        orders.updateOrderItemPrice(packing.id(), line.id(), BigDecimal.ONE);
        assertEquals(0, BigDecimal.ONE.compareTo(
                ctx.getOrderItemDao().findByOrderId(packing.id()).get(0).pricePerKg()));
    }

    @Test
    void onlyTheThreeNamedRolesMoveAPackageByHand() {
        InventoryPackage pkg = ctx.getPackageDao().findByFilter(hu.due.rewear.model.PackageFilter.empty()).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK).findFirst().orElseThrow();
        WarehouseLocation target = ctx.getLocationDao().findAll(true).stream()
                .filter(l -> l.active() && l.id() != pkg.locationId()).findFirst().orElseThrow();
        InventoryService inventory = ctx.getInventoryService();
        for (RoleCode role : List.of(RoleCode.SUPER_ADMIN, RoleCode.ADMIN, RoleCode.DELIVERY_DRIVER,
                RoleCode.SHIFT_LEAD)) {
            long id = signIn(role).id();
            refused("error.permission.stock_move",
                    () -> inventory.relocatePackage(pkg.id(), target.id(), null, id));
            refused("error.permission.stock_move",
                    () -> inventory.relocatePackages(List.of(pkg.id()), target.id(), null, id));
        }
        for (RoleCode role : List.of(RoleCode.MANAGER, RoleCode.OPERATOR, RoleCode.SUPPLY_DRIVER)) {
            long id = signIn(role).id();
            assertEquals(target.id(), inventory.relocatePackage(pkg.id(), target.id(), null, id).locationId());
        }
    }

    @Test
    void onlyADeliveryDriverCanBeGivenADeliveryRun() {
        signIn(RoleCode.MANAGER);
        Order draft = order(OrderStatus.DRAFT);
        User supply = ctx.getUserDao().findByUsername("forklift").orElseThrow();
        assertThrows(IllegalArgumentException.class,
                () -> ctx.getOrderService().assignForkliftAndDock(draft.id(), supply.id(), null));
        User delivery = ctx.getUserDao().findByUsername("forklift2").orElseThrow();
        assertEquals(delivery.id(),
                ctx.getOrderService().assignForkliftAndDock(draft.id(), delivery.id(), null).assignedForkliftId());
    }
}
