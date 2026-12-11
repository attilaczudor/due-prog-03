package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderItem;
import hu.due.rewear.model.OrderStatus;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers previously untested UI-reachable service write and export paths (audit finding C47):
 * {@link OrderService#changeOrderCurrency}, {@link OrderService#changeOrderStatus},
 * {@link PayrollService#deleteShift}, {@link SortingService#cancelRequest}, and
 * {@link CsvExportService#exportInvoices}.
 */
class UiReachableWritesTest {

    @TempDir
    Path tempDir;

    private AppContext openWorkspace() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("en");
        return new AppContext(
                new DatabaseManager(tempDir.resolve("writes.db")),
                new AppPreferences(tempDir.resolve("writes.properties")),
                i18n);
    }

    private InventoryPackage createInStockPackage(AppContext ctx, long userId, BigDecimal weightKg) {
        var dict = ctx.getDictionaryDao();
        var storage = ctx.getLocationDao().findByType(LocationType.STORAGE, true).get(0);
        return ctx.getInventoryService().createPackages(
                dict.findTargetGroups(true).get(0),
                dict.findGarmentTypes(true).get(0),
                dict.findQualityGrades(true).get(0),
                dict.findPackageTypes(true).get(0),
                storage, weightKg, 1, "C47 test bale", null, userId).get(0);
    }

    private User activeUser(AppContext ctx, RoleCode role, long excludeUserId) {
        return ctx.getUserDao().findAll().stream()
                .filter(u -> u.active() && u.roleCode() == role && u.id() != excludeUserId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No active demo user for role " + role));
    }

    @Test
    void changeOrderCurrencyRecalculatesOpenOrderItemsAndRejectsClosedOrInvoicedOrders() {
        AppContext ctx = openWorkspace();
        User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);

        InventoryPackage pkg = createInStockPackage(ctx, manager.id(), new BigDecimal("12"));
        long customerId = ctx.getCustomerDao().findAll(true).get(0).id();
        OrderService orders = ctx.getOrderService();
        Order order = orders.createOrder(customerId, "C47 currency switch", manager.id());
        orders.addPackageToOrder(order.id(), pkg.id(), null, manager.id());

        Order switched = orders.changeOrderCurrency(order.id(), "HUF");
        assertEquals("HUF", switched.effectiveCurrencyCode());
        List<OrderItem> hufItems = ctx.getOrderItemDao().findByOrderId(order.id());
        assertEquals(1, hufItems.size());
        assertEquals(0, pkg.effectivePricePerKg("HUF").compareTo(hufItems.get(0).pricePerKg()));
        assertEquals(0, hufItems.get(0).lineTotal().compareTo(switched.totalPrice()));

        // No-op switch returns unchanged order cleanly
        Order sameCurrency = orders.changeOrderCurrency(order.id(), "HUF");
        assertEquals("HUF", sameCurrency.effectiveCurrencyCode());
        assertEquals(0, switched.totalPrice().compareTo(sameCurrency.totalPrice()));

        // A prepayment is money in the order's currency, so it blocks further currency changes
        ctx.getInvoiceService().issueAdvanceInvoice(order.id(), BigDecimal.ONE, null, BusinessClock.today(),
                manager.id(), null);
        assertThrows(IllegalStateException.class,
                () -> orders.changeOrderCurrency(order.id(), "EUR"));

        // Closed (cancelled) order also rejects currency change
        Order cancelled = orders.createOrder(customerId, "C47 cancelled order", manager.id());
        orders.changeOrderStatus(cancelled.id(), OrderStatus.CANCELLED, manager.id());
        assertThrows(IllegalStateException.class,
                () -> orders.changeOrderCurrency(cancelled.id(), "HUF"));
    }

    @Test
    void changeOrderStatusDirectUiPathGuardsTransitionsRestoresAndReopens() {
        AppContext ctx = openWorkspace();
        User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);

        InventoryPackage pkg = createInStockPackage(ctx, manager.id(), new BigDecimal("10.00"));
        long customerId = ctx.getCustomerDao().findAll(true).get(0).id();
        OrderService orders = ctx.getOrderService();

        Order order = orders.createOrder(customerId, "C47 UI lifecycle", manager.id());
        orders.addPackageToOrder(order.id(), pkg.id(), null, manager.id());
        assertEquals(PackageStatus.RESERVED, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status());

        // DRAFT -> PACKING -> CANCELLED (releases package) -> DRAFT (re-reserves package)
        Order packing = orders.changeOrderStatus(order.id(), OrderStatus.PACKING, manager.id());
        assertEquals(OrderStatus.PACKING, packing.status());

        Order cancelled = orders.changeOrderStatus(order.id(), OrderStatus.CANCELLED, manager.id());
        assertEquals(OrderStatus.CANCELLED, cancelled.status());
        assertEquals(PackageStatus.IN_STOCK, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status());

        Order restored = orders.changeOrderStatus(order.id(), OrderStatus.DRAFT, manager.id());
        assertEquals(OrderStatus.DRAFT, restored.status());
        assertEquals(PackageStatus.RESERVED, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status());

        // If the released package is taken by another order, restoring CANCELLED -> DRAFT is refused
        orders.changeOrderStatus(order.id(), OrderStatus.CANCELLED, manager.id());
        Order competing = orders.createOrder(customerId, "C47 competing", manager.id());
        orders.addPackageToOrder(competing.id(), pkg.id(), null, manager.id());
        assertThrows(IllegalStateException.class,
                () -> orders.changeOrderStatus(order.id(), OrderStatus.DRAFT, manager.id()));

        // Ship competing order directly via UI status change: SHIPPED -> CANCELLED is rejected;
        // SHIPPED -> PACKING reopens and re-reserves; an active invoice blocks reopening.
        Order shipped = orders.changeOrderStatus(competing.id(), OrderStatus.SHIPPED, manager.id());
        assertEquals(OrderStatus.SHIPPED, shipped.status());
        assertEquals(PackageStatus.SHIPPED, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status());

        assertThrows(IllegalStateException.class,
                () -> orders.changeOrderStatus(competing.id(), OrderStatus.CANCELLED, manager.id()));

        Order reopened = orders.changeOrderStatus(competing.id(), OrderStatus.PACKING, manager.id());
        assertEquals(OrderStatus.PACKING, reopened.status());
        assertEquals(PackageStatus.RESERVED, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status());

        orders.changeOrderStatus(competing.id(), OrderStatus.SHIPPED, manager.id());
        ctx.getInvoiceService().ensureInvoiceForOrder(competing.id(), manager.id());
        assertThrows(OrderService.ActiveInvoiceException.class,
                () -> orders.changeOrderStatus(competing.id(), OrderStatus.PACKING, manager.id()));
    }

    @Test
    void payrollDeleteShiftRemovesOnlyTargetShiftAndRequiresPayrollRole() {
        AppContext ctx = openWorkspace();
        User superAdmin = ctx.getUserDao().findByUsername("superadmin").orElseThrow();
        User sorter = activeUser(ctx, RoleCode.SORTER, -1L);
        ctx.getSession().login(superAdmin);

        PayrollService payroll = ctx.getPayrollService();
        payroll.initializeDepartments();
        LocalDate day = BusinessClock.today();
        PayrollService.Workspace initial = payroll.workspace(day);
        long workerA = initial.workers().get(0).id();
        long workerB = initial.workers().get(1).id();
        long departmentId = initial.departments().get(0).id();

        int baselineCount = initial.shifts().size();
        payroll.saveShift(0, workerA, day, departmentId, RoleCode.SORTER, new BigDecimal("50"), false);
        payroll.saveShift(0, workerB, day, departmentId, RoleCode.SORTER, new BigDecimal("50"), false);

        List<PayrollService.Shift> afterInsert = payroll.workspace(day).shifts();
        assertEquals(baselineCount + 2, afterInsert.size());
        long firstShiftId = afterInsert.stream().filter(s -> s.workerId() == workerA).findFirst().orElseThrow().id();
        long secondShiftId = afterInsert.stream().filter(s -> s.workerId() == workerB).findFirst().orElseThrow().id();

        payroll.deleteShift(firstShiftId);
        List<PayrollService.Shift> afterDelete = payroll.workspace(day).shifts();
        assertEquals(baselineCount + 1, afterDelete.size());
        assertFalse(afterDelete.stream().anyMatch(s -> s.id() == firstShiftId));
        assertTrue(afterDelete.stream().anyMatch(s -> s.id() == secondShiftId));

        ctx.getSession().login(sorter);
        assertThrows(SecurityException.class, () -> payroll.deleteShift(secondShiftId));

        ctx.getSession().login(superAdmin);
        assertTrue(payroll.workspace(day).shifts().stream().anyMatch(s -> s.id() == secondShiftId));
    }

    @Test
    void sortingCancelRequestLetsOwningSorterCancelUndeliveredAndRejectsOthersOrDelivered() {
        AppContext ctx = openWorkspace();
        User sorter1 = ctx.getUserDao().findByUsername("sorter01").orElseThrow();
        User otherSorter = activeUser(ctx, RoleCode.SORTER, sorter1.id());
        User driver = activeUser(ctx, RoleCode.SUPPLY_DRIVER, -1L);
        ctx.getSession().login(sorter1);

        SortingService sorting = ctx.getSortingService();
        SortingService.Workspace workspace = sorting.workspace(BusinessClock.today());
        SortingService.Lot lot = workspace.lots().stream()
                .filter(l -> l.stored() && l.availableGrams() > 50_000)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected a stored raw lot with stock"));

        // 1. Owning sorter cancels an undelivered request
        long cancelledId = sorting.requestSupply(lot.id());
        sorting.cancelRequest(cancelledId);
        SortingService.Request cancelledRow = sorting.workspace(BusinessClock.today()).requests().stream()
                .filter(r -> r.id() == cancelledId)
                .findFirst()
                .orElseThrow();
        assertFalse(cancelledRow.awaitingDelivery());
        assertNotNull(cancelledRow.cancelledAt());

        // 2. Another sorter cannot cancel sorter01's open request, nor can an already delivered request be cancelled
        long openId = sorting.requestSupply(lot.id());
        ctx.getSession().login(otherSorter);
        assertThrows(IllegalStateException.class, () -> sorting.cancelRequest(openId));

        ctx.getSession().login(driver);
        sorting.deliver(openId, new BigDecimal("10.00"));

        ctx.getSession().login(sorter1);
        assertThrows(IllegalStateException.class, () -> sorting.cancelRequest(openId));
    }

    @Test
    void csvExportInvoicesWritesUtf8BomNeutralisesFormulasAndHandlesNullDueDate() throws Exception {
        AppContext ctx = openWorkspace();
        User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);

        LocalDate today = LocalDate.of(2026, 12, 10);
        Invoice formulaCreated = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.OTHER_INCOME, null,
                "=SUM(A1:A2)", "12345678-2-42", "Budapest", "formula@example.com",
                "Misc income", new BigDecimal("2"), "kg", new BigDecimal("10.50"),
                new BigDecimal("27"), today, null, InvoiceStatus.ISSUED, manager.id());
        Invoice formulaNoDue = new Invoice(
                formulaCreated.id(), formulaCreated.invoiceNumber(), formulaCreated.direction(),
                formulaCreated.category(), formulaCreated.orderId(), formulaCreated.orderNumber(),
                formulaCreated.customerId(), formulaCreated.partnerName(), formulaCreated.partnerTaxNumber(),
                formulaCreated.partnerAddress(), formulaCreated.partnerEmail(), formulaCreated.status(),
                formulaCreated.issueDate(), null, formulaCreated.paidDate(),
                formulaCreated.netAmount(), formulaCreated.vatRate(), formulaCreated.taxTypeCode(),
                formulaCreated.vatAmount(), formulaCreated.grossAmount(), formulaCreated.currency(),
                formulaCreated.exchangeRate(), formulaCreated.attachmentPath(), formulaCreated.createdBy(),
                formulaCreated.createdByName(), formulaCreated.createdAt());

        Invoice hufWithDue = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.INCOMING, InvoiceCategory.UTILITIES, null,
                null, "Utility Kft.", "", "Budapest", "util@example.com",
                "Power", new BigDecimal("1"), "pcs", new BigDecimal("12500"),
                new BigDecimal("27"), null, "HUF", today, today.plusDays(14),
                InvoiceStatus.ISSUED, manager.id());

        Path csv = tempDir.resolve("nested/invoices-export.csv");
        ctx.getCsvExportService().exportInvoices(List.of(formulaNoDue, hufWithDue), csv);

        String content = Files.readString(csv, StandardCharsets.UTF_8);
        assertTrue(content.startsWith("\uFEFF"), "Expected UTF-8 BOM at start of exported CSV");
        String[] lines = content.substring(1).stripTrailing().split("\\R");
        assertEquals(3, lines.length, "Header + 2 invoice rows expected");
        assertTrue(lines[0].startsWith("Invoice Number,Direction,Category,"));
        assertTrue(lines[1].contains("'=SUM(A1:A2)"), "Formula prefix must be neutralised: " + lines[1]);
        assertTrue(lines[1].contains(",2026-12-10,,"), "Null due date should export as empty column: " + lines[1]);
        assertTrue(lines[2].contains(",2026-12-10,2026-12-24,"), "Explicit due date should appear: " + lines[2]);
    }
}
