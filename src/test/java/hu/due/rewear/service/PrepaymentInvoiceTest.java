package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceItem;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.TaxType;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What may be billed before an order ships, and how the final invoice takes it off. */
class PrepaymentInvoiceTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;
    private long userId;
    private long orderId;

    @BeforeEach
    void setUp() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(tempDir.resolve("prepayment.db")),
                new AppPreferences(tempDir.resolve("prepayment.properties")), i18n);
        ctx.getSession().login(ctx.getUserDao().findByUsername("admin").orElseThrow());
        userId = ctx.getSession().requireCurrentUser().id();
        var buyer = ctx.getCustomerDao().findBuyers(true).get(0);
        var pkg = ctx.getPackageDao().findByFilter(null).stream().filter(p -> p.status() == PackageStatus.IN_STOCK)
                .findFirst().orElseThrow();
        orderId = ctx.getOrderService().createOrder(buyer.id(), "EUR", null, userId).id();
        ctx.getOrderService().addPackageToOrder(orderId, pkg.id(), BigDecimal.TEN, userId);
    }

    @Test
    void aNormalInvoiceWaitsForShippingAndThePrepaymentIsTakenOffIt() {
        InvoiceService invoices = ctx.getInvoiceService();
        assertThrows(IllegalStateException.class, () -> invoices.ensureInvoiceForOrder(orderId, userId));
        BigDecimal worth = ctx.getOrderDao().findById(orderId).orElseThrow().totalPrice();

        LocalDate received = BusinessClock.today().minusDays(2);
        Invoice advance = invoices.issueAdvanceInvoice(orderId, new BigDecimal("40"), tax("HU-27"), received,
                userId, null);
        assertEquals(InvoiceCategory.ADVANCE_PAYMENT, advance.category());
        assertEquals(InvoiceStatus.PAID, advance.status());
        assertEquals(received, advance.paidDate());
        assertEquals(0, new BigDecimal("50.80").compareTo(advance.grossAmount()));
        assertEquals(received, ctx.getInvoiceDao().supplyDate(advance));
        assertThrows(IllegalStateException.class,
                () -> invoices.changeStatus(advance.id(), InvoiceStatus.ISSUED, userId));
        assertThrows(IllegalStateException.class, () -> ctx.getOrderService().cancelOrder(orderId, userId));

        ctx.getOrderService().shipOrder(orderId, userId);
        assertThrows(IllegalArgumentException.class,
                () -> invoices.saveReviewedOrder(invoices.reviewOrder(orderId), tax("EU-0"), userId),
                "one invoice has one VAT type");
        Invoice sale = invoices.ensureInvoiceForOrder(orderId, userId);
        assertEquals("HU-27", sale.effectiveTaxTypeCode());
        assertEquals(0, worth.subtract(new BigDecimal("40")).compareTo(sale.netAmount()));
        List<InvoiceItem> lines = invoices.findItems(sale.id());
        assertEquals(2, lines.size());
        assertEquals(0, new BigDecimal("-40").compareTo(lines.get(1).lineNet()));
        assertTrue(lines.get(1).description().endsWith(advance.invoiceNumber()));

        assertThrows(IllegalStateException.class, () -> invoices.issueCreditNote(advance.id(), userId),
                "the final invoice still relies on it");
        invoices.issueCreditNote(sale.id(), userId);
        invoices.issueCreditNote(advance.id(), userId);
        assertEquals(0, ctx.getInvoiceDao().findActiveAdvances(orderId).size());
    }

    @Test
    void aPrepaymentIsNeverMoreThanTheOrderAndNeverFromTheFuture() {
        InvoiceService invoices = ctx.getInvoiceService();
        BigDecimal worth = ctx.getOrderDao().findById(orderId).orElseThrow().totalPrice();
        LocalDate today = BusinessClock.today();
        assertThrows(IllegalStateException.class, () -> invoices.issueAdvanceInvoice(orderId,
                worth.add(BigDecimal.ONE), tax("HU-27"), today, userId, null));
        assertThrows(IllegalArgumentException.class, () -> invoices.issueAdvanceInvoice(orderId,
                BigDecimal.ONE, tax("HU-27"), today.plusDays(1), userId, null));
        assertThrows(IllegalArgumentException.class, () -> invoices.issueAdvanceInvoice(orderId,
                BigDecimal.ZERO, tax("HU-27"), today, userId, null));

        invoices.issueAdvanceInvoice(orderId, worth, tax("HU-27"), today, userId, null);
        ctx.getOrderService().shipOrder(orderId, userId);
        Invoice sale = invoices.ensureInvoiceForOrder(orderId, userId);
        assertEquals(0, sale.grossAmount().signum());
        assertEquals(InvoiceStatus.PAID, sale.status(), "nothing is left to collect");
    }

    @Test
    void aProFormaShowsTheAmountStillDueWithoutBecomingAnInvoice() {
        long before = ctx.getInvoiceDao().count();
        InvoiceService.ProForma proForma = ctx.getInvoiceService().proForma(orderId);
        assertEquals(0, ctx.getOrderDao().findById(orderId).orElseThrow().totalPrice()
                .compareTo(proForma.invoice().netAmount()));
        assertEquals(before, ctx.getInvoiceDao().count());
    }

    private TaxType tax(String code) {
        return ctx.getFinanceConfigDao().findTaxTypeByCode(code).orElseThrow();
    }
}
