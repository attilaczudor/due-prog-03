package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.Customer;
import hu.due.rewear.model.FinancialSummary;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderItem;
import hu.due.rewear.model.OrderStatus;
import hu.due.rewear.model.PartnerType;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.TaxType;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InvoiceAndReversibleOrderTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;
    private long userId;

    @BeforeEach
    void setUp() {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("inv-order-test.db"));
        AppPreferences prefs = new AppPreferences(tempDir.resolve("prefs.properties"));
        I18nManager i18n = new I18nManager();
        i18n.setLanguage("hu");
        ctx = new AppContext(db, prefs, i18n);
        var user = ctx.getUserDao().findByUsername("superadmin").orElseThrow();
        ctx.getSession().login(user);
        userId = user.id();
    }

    @Test
    void manualInvoicesSavePartnerVatAndReceiptTogether() throws Exception {
        var service = ctx.getInvoiceService();
        var vault = ctx.getReceiptVaultService();
        var tax = ctx.getFinanceConfigDao().findTaxTypeByCode("HU-5").orElseThrow();
        var supplier = new InvoiceService.ManualPartner(null, "Manual supplier", "TEST-2345", "", "", "HU", false);
        Path receipt = Files.writeString(tempDir.resolve("receipt.pdf"), "%PDF-1.4\n", StandardCharsets.US_ASCII);
        var today = BusinessClock.today();
        var expense = new InvoiceService.ManualEntry(InvoiceDirection.INCOMING, InvoiceCategory.OTHER_EXPENSE,
                "EXP-RECEIPT-1", supplier, List.of(), new BigDecimal("100.00"), tax, "EUR",
                today, today, InvoiceStatus.ISSUED, userId, receipt);
        Invoice saved = service.saveManualEntry(expense, vault);
        assertEquals(PartnerType.SUPPLIER, ctx.getCustomerDao().findById(saved.customerId()).orElseThrow().partnerType());
        assertEquals("HU-5", saved.effectiveTaxTypeCode());
        assertEquals(0, new BigDecimal("105.00").compareTo(saved.grossAmount()));
        assertTrue(vault.resolveAttachment(saved).isPresent());
        assertEquals(1, service.findItems(saved.id()).size());
        assertEquals(1, ctx.getInvoiceArchiveService().countInvoices());

        long totalPartners = ctx.getCustomerDao().findAll(false).size();
        var other = new InvoiceService.ManualPartner(null, "Discarded supplier", "TEST-6789", "", "", "HU", false);
        var duplicate = new InvoiceService.ManualEntry(expense.direction(), expense.category(), expense.invoiceNumber(),
                other, List.of(), BigDecimal.TEN, tax, "EUR", today, today, expense.status(), userId, receipt);
        assertThrows(hu.due.rewear.dao.DaoException.class, () -> service.saveManualEntry(duplicate, vault));
        assertEquals(totalPartners, ctx.getCustomerDao().findAll(false).size());
        assertEquals(1, vault.countVaultFiles());

        var archiveFailure = new InvoiceService.ManualEntry(expense.direction(), expense.category(), "EXP-ARCHIVE-FAIL",
                other, List.of(), BigDecimal.TEN, tax, "EUR", today, today, expense.status(), userId, receipt);
        try (var conn = ctx.getDatabaseManager().getConnection(); var statement = conn.createStatement()) {
            statement.execute("""
                    CREATE TRIGGER reject_pdf_path BEFORE UPDATE OF archived_pdf_path ON invoices
                    BEGIN SELECT RAISE(ABORT, 'Simulated archive link failure'); END
                    """);
            assertThrows(hu.due.rewear.dao.DaoException.class, () -> service.saveManualEntry(archiveFailure, vault));
            statement.execute("DROP TRIGGER reject_pdf_path");
        }
        assertEquals(totalPartners, ctx.getCustomerDao().findAll(false).size());
        assertEquals(1, ctx.getInvoiceArchiveService().countInvoices());
        assertEquals(1, vault.countVaultFiles());

        Path badFile = Files.writeString(tempDir.resolve("invalid.pdf"), "not a PDF");
        var invalid = new InvoiceService.ManualEntry(expense.direction(), expense.category(), "EXP-INVALID",
                other, List.of(), BigDecimal.TEN, tax, "EUR", today, today, expense.status(), userId, badFile);
        assertThrows(java.io.IOException.class, () -> service.saveManualEntry(invalid, vault));
        assertEquals(totalPartners, ctx.getCustomerDao().findAll(false).size());
        assertEquals(1, vault.countVaultFiles());

        var existing = new InvoiceService.ManualPartner(saved.customerId(), supplier.name(), supplier.taxNumber(),
                supplier.address(), supplier.email(), supplier.country(), true);
        var income = new InvoiceService.ManualEntry(InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES,
                null, existing, List.of(new InvoiceService.InvoiceLineInput("Item", BigDecimal.ONE, "db", BigDecimal.TEN)),
                null, tax, "EUR", today, today, InvoiceStatus.ISSUED, userId, null);
        Invoice linked = service.saveManualEntry(income, vault);
        assertEquals(saved.customerId(), linked.customerId());
        assertEquals(PartnerType.BOTH, ctx.getCustomerDao().findById(linked.customerId()).orElseThrow().partnerType());
    }

    @Test
    void orderInvoiceRequiresLatestReviewedLinesAndReusesExistingInvoice() {
        var partner = ctx.getCustomerDao().findBuyers(true).get(0);
        var order = ctx.getOrderService().createOrder(partner.id(), "EUR", null, userId);
        var pkg = ctx.getPackageDao().findByFilter(null).stream().filter(p -> p.status() == PackageStatus.IN_STOCK)
                .findFirst().orElseThrow();
        ctx.getOrderService().addPackageToOrder(order.id(), pkg.id(), BigDecimal.TEN, userId);
        var service = ctx.getInvoiceService();
        var reviewed = service.reviewOrder(order.id());
        ctx.getOrderService().updateOrderItemPrice(order.id(), reviewed.items().get(0).id(), new BigDecimal("12.75"));
        assertThrows(InvoiceService.OrderChangedException.class, () -> service.saveReviewedOrder(reviewed, null, userId));
        assertTrue(ctx.getInvoiceDao().findByOrderId(order.id()).isEmpty());
        ctx.getOrderService().shipOrder(order.id(), userId);
        var latest = service.reviewOrder(order.id());
        Invoice saved = service.saveReviewedOrder(latest, null, userId);
        assertEquals(partner.id(), saved.customerId());
        assertEquals(0, latest.items().get(0).lineTotal().compareTo(saved.netAmount()));
        assertEquals(saved.id(), service.saveReviewedOrder(latest, null, userId).id());
        assertEquals(1, ctx.getInvoiceArchiveService().countInvoices());
    }

    @Test
    void invalidVatLeavesOrdersInvoicesAndDocumentsUntouched() {
        var invoices = ctx.getInvoiceService();
        long invoiceCount = ctx.getInvoiceDao().count();
        int reportCount = ctx.getNavReportDao().findAll().size();
        BigDecimal negative = new BigDecimal("-0.001");
        var tax = ctx.getFinanceConfigDao().findTaxTypeByCode("EU-0").orElseThrow();
        var mismatch = new TaxType(tax.id(), tax.code(), tax.nameEn(), tax.nameHu(), BigDecimal.ONE,
                tax.countryScope(), tax.active());
        var invalid = new TaxType(tax.id(), tax.code(), tax.nameEn(), tax.nameHu(), negative,
                tax.countryScope(), tax.active());
        var entry = new InvoiceService.ManualEntry(InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null,
                new InvoiceService.ManualPartner(null, "VAT fixture", "", "", "", "HU", false), List.of(),
                BigDecimal.TEN, invalid, "EUR", BusinessClock.today(), BusinessClock.today(), InvoiceStatus.ISSUED,
                userId, null);
        long orderId = newOrderForVat();
        var review = invoices.reviewOrder(orderId);

        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> manualVatInvoice(negative, "EU-0")),
                () -> assertThrows(IllegalArgumentException.class, () -> manualVatInvoice(BigDecimal.ONE, "EU-0")),
                () -> assertThrows(IllegalArgumentException.class, () -> invoices.saveManualEntry(entry, ctx.getReceiptVaultService())),
                () -> assertThrows(IllegalArgumentException.class, () -> invoices.ensureInvoiceForOrder(orderId, negative, userId)),
                () -> assertThrows(IllegalArgumentException.class, () -> invoices.saveReviewedOrder(review, mismatch, userId)),
                () -> assertThrows(IllegalArgumentException.class, () -> invoices.saveReviewedOrder(review, invalid, userId)));
        assertEquals(invoiceCount, ctx.getInvoiceDao().count());
        assertEquals(reportCount, ctx.getNavReportDao().findAll().size());
        assertTrue(ctx.getInvoiceDao().findByOrderId(orderId).isEmpty());
        assertEquals(0, ctx.getInvoiceArchiveService().countInvoices());
    }

    @Test
    void configuredReducedRateStaysWithItsCodeOnOrderAndManualInvoices() {
        var tax = ctx.getFinanceConfigDao().findTaxTypeByCode("HU-5").orElseThrow();
        var invoices = ctx.getInvoiceService();
        Invoice fromOrder = invoices.ensureInvoiceForOrder(newOrderForVat(), tax.ratePercent(), userId);
        Invoice manual = manualVatInvoice(tax.ratePercent(), null);
        for (Invoice invoice : List.of(fromOrder, manual)) {
            var stored = ctx.getInvoiceDao().findById(invoice.id()).orElseThrow();
            assertEquals(tax.code(), stored.effectiveTaxTypeCode());
            assertEquals(0, tax.ratePercent().compareTo(stored.vatRate()));
            BigDecimal expectedVat = stored.netAmount().multiply(new BigDecimal("0.05")).setScale(2, RoundingMode.HALF_UP);
            assertEquals(0, expectedVat.compareTo(stored.vatAmount()));
            String path = ctx.getDatabaseManager().executeInTransaction(conn -> ctx.getInvoiceDao().findArchivedPdfPath(conn, stored.id()));
            assertTrue(ctx.getInvoiceArchiveService().resolve(path).isPresent());
        }
    }

    private long newOrderForVat() {
        var buyer = ctx.getCustomerDao().findBuyers(true).get(0);
        var pkg = ctx.getPackageDao().findByFilter(null).stream().filter(p -> p.status() == PackageStatus.IN_STOCK)
                .findFirst().orElseThrow();
        long orderId = ctx.getOrderService().createOrder(buyer.id(), "EUR", null, userId).id();
        ctx.getOrderService().addPackageToOrder(orderId, pkg.id(), BigDecimal.TEN, userId);
        ctx.getOrderService().shipOrder(orderId, userId);
        return orderId;
    }

    private Invoice manualVatInvoice(BigDecimal rate, String code) {
        var date = BusinessClock.today();
        return ctx.getInvoiceService().createManualInvoice(InvoiceDirection.INCOMING, InvoiceCategory.OTHER_EXPENSE,
                null, null, "VAT fixture", "", "", "", "Bales", BigDecimal.ONE, "kg", new BigDecimal("100"),
                rate, code, "EUR", date, date, InvoiceStatus.ISSUED, userId);
    }

    @Test
    void issuedInvoiceLocksOrderEditsUntilCreditedAndKeepsCorrectionHistory() {
        assertInvoiceCorrection(InvoiceStatus.ISSUED);
    }

    @Test
    void paidInvoiceCanBeReissuedAfterCreditWithoutChangingItsPaymentHistory() {
        assertInvoiceCorrection(InvoiceStatus.PAID);
    }

    private void assertInvoiceCorrection(InvoiceStatus originalStatus) {
        var orders = ctx.getOrderService();
        var invoices = ctx.getInvoiceService();
        var dao = ctx.getInvoiceDao();
        var buyer = ctx.getCustomerDao().findBuyers(true).get(0);
        long orderId = orders.createOrder(buyer.id(), "EUR", null, userId).id();
        var stock = ctx.getPackageDao().findByFilter(null).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK).limit(2).toList();
        orders.addPackageToOrder(orderId, stock.get(0).id(), BigDecimal.TEN, userId);
        orders.shipOrder(orderId, userId);
        Invoice original = invoices.ensureInvoiceForOrder(orderId, userId);
        if (originalStatus == InvoiceStatus.PAID) {
            invoices.changeStatus(original.id(), originalStatus, userId);
        }
        OrderItem line = ctx.getOrderItemDao().findByOrderId(orderId).get(0);

        assertAll("an order with a current invoice cannot change financially",
                () -> assertThrows(IllegalStateException.class,
                        () -> orders.addPackageToOrder(orderId, stock.get(1).id(), BigDecimal.TEN, userId)),
                () -> assertThrows(IllegalStateException.class, () -> orders.removeItemFromOrder(orderId, line.id(), userId)),
                () -> assertThrows(IllegalStateException.class, () -> orders.updateOrderItemPrice(orderId, line.id(), BigDecimal.ONE)),
                () -> assertThrows(IllegalStateException.class, () -> orders.changeOrderCurrency(orderId, "HUF")),
                () -> assertThrows(IllegalStateException.class, () -> orders.cancelOrder(orderId, userId)));
        assertEquals(List.of(line), ctx.getOrderItemDao().findByOrderId(orderId));
        assertEquals(PackageStatus.IN_STOCK, ctx.getPackageDao().findById(stock.get(1).id()).orElseThrow().status());

        Invoice credit = invoices.issueCreditNote(original.id(), userId);
        assertEquals(InvoiceCategory.CREDIT_NOTE, credit.category());
        Long creditedId = ctx.getDatabaseManager().executeInTransaction(conn -> dao.findCreditForInvoiceId(conn, credit.id()));
        assertEquals(original.id(), creditedId);
        assertEquals(originalStatus == InvoiceStatus.PAID ? InvoiceStatus.PAID : InvoiceStatus.CANCELLED,
                dao.findById(original.id()).orElseThrow().status());
        assertEquals(original.id(), dao.findByOrderId(orderId).orElseThrow().id());
        assertTrue(invoices.history(original.id()).stream().anyMatch(event -> event.eventType().equals("CREDIT_NOTE_ISSUED")));

        orders.changeOrderStatus(orderId, OrderStatus.PACKING, userId);
        var corrected = orders.updateOrderItemPrice(orderId, line.id(), BigDecimal.valueOf(18));
        orders.shipOrder(orderId, userId);
        Invoice replacement = invoices.ensureInvoiceForOrder(orderId, userId);
        assertNotEquals(original.invoiceNumber(), replacement.invoiceNumber());
        assertEquals(0, corrected.totalPrice().compareTo(replacement.netAmount()));
        assertNotEquals(0, original.netAmount().compareTo(replacement.netAmount()));
        assertEquals(replacement.id(), invoices.ensureInvoiceForOrder(orderId, userId).id());
        for (Invoice document : List.of(original, credit, replacement)) {
            String path = ctx.getDatabaseManager().executeInTransaction(conn -> dao.findArchivedPdfPath(conn, document.id()));
            assertTrue(ctx.getInvoiceArchiveService().resolve(path).isPresent());
        }
    }

    @Test
    void supportsReversibleOrderStatusTransitionsIncludingUndoShipAndRestoreCancelled() {
        Order packingOrder = ctx.getOrderDao().findAll().stream()
                .filter(o -> o.status() == OrderStatus.PACKING)
                .findFirst().orElseThrow();
        List<OrderItem> items = ctx.getOrderItemDao().findByOrderId(packingOrder.id());
        assertTrue(!items.isEmpty());
        // The demo hands this order to a delivery driver, and an assigned order may only ship once every
        // package has been scanned at handover. This test covers the plain path, so take the driver off it.
        ctx.getOrderService().assignForkliftAndDock(packingOrder.id(), null, null);

        // 1. Ship the order -> packages become SHIPPED
        Order shipped = ctx.getOrderService().changeOrderStatus(packingOrder.id(), OrderStatus.SHIPPED, userId);
        assertEquals(OrderStatus.SHIPPED, shipped.status());
        assertNotNull(shipped.shippedAt());
        for (OrderItem oi : items) {
            InventoryPackage p = ctx.getPackageDao().findById(oi.packageId()).orElseThrow();
            assertEquals(PackageStatus.SHIPPED, p.status());
        }

        // 2. Undo shipment -> revert SHIPPED back to PACKING -> packages return to RESERVED.
        // A shipped order with a live invoice cannot be reopened (the invoice says the goods left); the route
        // is a credit note first.
        ctx.getInvoiceDao().findByOrderId(packingOrder.id())
                .filter(invoice -> invoice.status() != hu.due.rewear.model.InvoiceStatus.CANCELLED)
                .ifPresent(invoice -> {
                    assertThrows(IllegalStateException.class, () ->
                            ctx.getOrderService().changeOrderStatus(packingOrder.id(), OrderStatus.PACKING, userId));
                    ctx.getInvoiceService().issueCreditNote(invoice.id(), userId);
                });
        Order reverted = ctx.getOrderService().changeOrderStatus(packingOrder.id(), OrderStatus.PACKING, userId);
        assertEquals(OrderStatus.PACKING, reverted.status());
        assertNull(reverted.shippedAt());
        for (OrderItem oi : items) {
            InventoryPackage p = ctx.getPackageDao().findById(oi.packageId()).orElseThrow();
            assertEquals(PackageStatus.RESERVED, p.status());
        }

        // 3. Cancel order -> packages released back to IN_STOCK. The demo order has a prepayment, which has to
        // be reversed first.
        assertThrows(IllegalStateException.class, () ->
                ctx.getOrderService().changeOrderStatus(packingOrder.id(), OrderStatus.CANCELLED, userId));
        ctx.getInvoiceDao().findActiveAdvances(packingOrder.id())
                .forEach(advance -> ctx.getInvoiceService().issueCreditNote(advance.id(), userId));
        Order cancelled = ctx.getOrderService().changeOrderStatus(packingOrder.id(), OrderStatus.CANCELLED, userId);
        assertEquals(OrderStatus.CANCELLED, cancelled.status());
        for (OrderItem oi : items) {
            InventoryPackage p = ctx.getPackageDao().findById(oi.packageId()).orElseThrow();
            assertEquals(PackageStatus.IN_STOCK, p.status());
        }

        // 4. Restore cancelled order back to DRAFT -> packages re-reserved cleanly
        Order restored = ctx.getOrderService().changeOrderStatus(packingOrder.id(), OrderStatus.DRAFT, userId);
        assertEquals(OrderStatus.DRAFT, restored.status());
        for (OrderItem oi : items) {
            InventoryPackage p = ctx.getPackageDao().findById(oi.packageId()).orElseThrow();
            assertEquals(PackageStatus.RESERVED, p.status());
        }
    }

    @Test
    void managesOutgoingAndIncomingInvoicesCalculatesPnlAndExportsCombinedPdf() throws Exception {
        // Seeded starter invoices should exist
        List<Invoice> initial = ctx.getInvoiceDao().findAll();
        assertTrue(initial.size() >= 5, "Starter outgoing + incoming invoices should be seeded");

        // Create a manual incoming expense invoice
        Invoice expense = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.INCOMING,
                InvoiceCategory.TRANSPORT_LOGISTICS,
                null,
                "TransEuro Freight Kft.",
                "HU-12345678-2-41",
                "1117 Budapest, Budafoki út 56.",
                "billing@transeuro.hu",
                "Pallet freight Budapest -> Dunaújváros",
                BigDecimal.ONE,
                "fuvar",
                new BigDecimal("100.00"),
                new BigDecimal("27.00"),
                BusinessClock.today(),
                BusinessClock.today().plusDays(14),
                InvoiceStatus.ISSUED,
                userId
        );
        assertEquals(new BigDecimal("127.00"), expense.grossAmount());
        assertEquals(InvoiceStatus.ISSUED, expense.status());

        // Mark paid then revert back to ISSUED
        Invoice paid = ctx.getInvoiceService().changeStatus(expense.id(), InvoiceStatus.PAID, userId);
        assertEquals(InvoiceStatus.PAID, paid.status());
        assertNotNull(paid.paidDate());

        Invoice reverted = ctx.getInvoiceService().changeStatus(expense.id(), InvoiceStatus.ISSUED, userId);
        assertEquals(InvoiceStatus.ISSUED, reverted.status());
        assertNull(reverted.paidDate());

        // Financial summary math check (separate per-currency ledgers)
        FinancialSummary summary = ctx.getInvoiceService().computeSummary(ctx.getInvoiceDao().findAll());
        var eurTotals = summary.forCurrency("EUR", 2);
        var hufTotals = summary.forCurrency("HUF", 0);
        assertTrue(eurTotals.totalIncome().compareTo(BigDecimal.ZERO) > 0
                || hufTotals.totalIncome().compareTo(BigDecimal.ZERO) > 0);
        assertTrue(eurTotals.totalExpenses().compareTo(BigDecimal.ZERO) > 0);
        assertEquals(eurTotals.totalIncome().subtract(eurTotals.totalExpenses()), eurTotals.netBalance());
        assertEquals(hufTotals.totalIncome().subtract(hufTotals.totalExpenses()), hufTotals.netBalance());

        // Combined Delivery Note + Invoice A4 PDF export
        Order order = ctx.getOrderDao().findAll().stream()
                .filter(o -> o.status() == OrderStatus.SHIPPED)
                .findFirst().orElseThrow();
        Customer cust = ctx.getCustomerDao().findById(order.customerId()).orElseThrow();
        Invoice orderInv = ctx.getInvoiceService().ensureInvoiceForOrder(order.id(), InvoiceService.DEFAULT_VAT_RATE, userId);

        DocumentPageSource dnSrc = ctx.getDeliveryNotePdfExporter()
                .createPageSource(order, cust, ctx.getOrderItemDao().findByOrderId(order.id()));
        DocumentPageSource invSrc = ctx.getInvoicePdfExporter()
                .createPageSource(orderInv, ctx.getInvoiceService().findItems(orderInv.id()));

        Path combinedPdf = tempDir.resolve("combined-order-docs.pdf");
        InvoicePdfExporter.exportCombined(List.of(dnSrc, invSrc), combinedPdf);
        assertTrue(Files.exists(combinedPdf));
        byte[] bytes = Files.readAllBytes(combinedPdf);
        assertTrue(bytes.length > 5000);
        assertEquals("%PDF-", new String(bytes, 0, 5, StandardCharsets.US_ASCII));
    }
}
