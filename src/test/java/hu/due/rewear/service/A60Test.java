package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.PartnerType;
import hu.due.rewear.model.TaxType;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.YearMonth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class A60Test {

    private static final String BUYER_NUMBER = "SK2020999888";

    @TempDir
    Path temp;

    private AppContext ctx;
    private long userId;
    private long buyerId;

    @BeforeEach
    void setUp() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(temp.resolve("a60.db")),
                new AppPreferences(temp.resolve("a60.properties")), i18n);
        ctx.getSession().login(ctx.getUserDao().findByUsername("admin").orElseThrow());
        userId = ctx.getSession().requireCurrentUser().id();
        buyerId = ctx.getCustomerDao().insert("A60 Buyer", PartnerType.CUSTOMER, "", "", "", "Bratislava",
                "SK 2020 999 888", "SK", "EUR");
    }

    private long order() {
        var pkg = ctx.getPackageDao().findByFilter(null).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK).findFirst().orElseThrow();
        long id = ctx.getOrderService().createOrder(buyerId, "EUR", null, userId).id();
        ctx.getOrderService().addPackageToOrder(id, pkg.id(), BigDecimal.TEN, userId);
        return id;
    }

    private TaxType tax(String code) {
        return ctx.getFinanceConfigDao().findTaxTypeByCode(code).orElseThrow();
    }

    /** The demo data has EU sales of its own, so only this buyer's lines are counted. */
    private java.util.List<A60Service.Entry> entries(YearMonth month) {
        return ctx.getA60Service().report(month).entries().stream()
                .filter(e -> e.vatNumber().equals(BUYER_NUMBER)).toList();
    }

    private static BigDecimal forints(java.util.List<A60Service.Entry> entries) {
        return entries.stream().map(A60Service.Entry::forints).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Test
    void theWholeSupplyIsListedOnceAndItsCreditNoteTakesItBack() throws Exception {
        InvoiceService invoices = ctx.getInvoiceService();
        long orderId = order();
        BigDecimal worth = ctx.getOrderDao().findById(orderId).orElseThrow().totalPrice();
        invoices.issueAdvanceInvoice(orderId, new BigDecimal("40"), tax("EU-0"), BusinessClock.today(),
                userId, null);
        YearMonth now = YearMonth.from(BusinessClock.today());
        assertEquals(0, entries(now).size(), "money received in advance is not a supply");

        ctx.getOrderService().shipOrder(orderId, userId);
        Invoice sale = invoices.ensureInvoiceForOrder(orderId, tax("EU-0"), userId);

        var listed = entries(now);
        assertEquals(1, listed.size());
        assertEquals(0, worth.compareTo(listed.get(0).amount()), "the value before the prepayment came off");
        assertEquals(0, worth.multiply(sale.exchangeRate()).compareTo(listed.get(0).forints()));

        invoices.issueCreditNote(sale.id(), userId);
        var afterwards = entries(now);
        assertEquals(2, afterwards.size());
        assertEquals(0, forints(afterwards).signum());
        assertTrue(afterwards.stream().anyMatch(e -> e.reverses().equals(sale.invoiceNumber() + " (" + now + ")")));
        var buyer = ctx.getA60Service().report(now).buyers().stream()
                .filter(b -> b.vatNumber().equals(BUYER_NUMBER)).findFirst().orElseThrow();
        assertEquals(2, buyer.documents());

        Path csv = temp.resolve("a60.csv");
        ctx.getCsvExportService().exportA60(ctx.getA60Service().report(now), csv);
        assertTrue(Files.readString(csv).contains(sale.invoiceNumber()));
    }

    @Test
    void domesticVatSalesAndDraftsAreNotListed() {
        InvoiceService invoices = ctx.getInvoiceService();
        long domestic = order();
        ctx.getOrderService().shipOrder(domestic, userId);
        invoices.ensureInvoiceForOrder(domestic, tax("HU-27"), userId);
        YearMonth now = YearMonth.from(BusinessClock.today());
        assertEquals(0, entries(now).size());

        long shipped = order();
        ctx.getOrderService().shipOrder(shipped, userId);
        Invoice sale = invoices.ensureInvoiceForOrder(shipped, tax("EU-0"), userId);
        assertEquals(1, entries(now).size());

        execute("UPDATE invoices SET status = 'DRAFT' WHERE id = ?", sale.id());
        assertEquals(0, entries(now).size());
        invoices.issueCreditNote(sale.id(), userId);
        assertEquals(0, entries(now).size(), "a draft that was cancelled never was a sale");
    }

    @Test
    void aLateInvoiceBelongsToTheFifteenthAfterTheSupply() {
        long orderId = order();
        ctx.getOrderService().shipOrder(orderId, userId);
        LocalDate supplied = BusinessClock.today().minusMonths(3).withDayOfMonth(10);
        execute("UPDATE orders SET shipped_at = '" + supplied + "T10:00:00Z' WHERE id = ?", orderId);
        ctx.getInvoiceService().ensureInvoiceForOrder(orderId, tax("EU-0"), userId);

        assertEquals(0, entries(YearMonth.from(BusinessClock.today())).size());
        var listed = entries(YearMonth.from(supplied).plusMonths(1));
        assertEquals(1, listed.size());
        assertEquals(supplied.plusMonths(1).withDayOfMonth(15), listed.get(0).taxDate());
    }

    private void execute(String sql, long id) {
        try (Connection conn = ctx.getDatabaseManager().getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
