package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.PackageFilter;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.TaxType;
import hu.due.rewear.model.VatTreatment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VatTreatmentTest {

    @TempDir
    Path temp;

    private AppContext ctx;

    @BeforeEach
    void setUp() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(temp.resolve("vat.db")),
                new AppPreferences(temp.resolve("vat.properties")), i18n);
    }

    private long signIn(String username) {
        var user = ctx.getUserDao().findByUsername(username).orElseThrow();
        ctx.getSession().login(user);
        return user.id();
    }

    private Order uninvoicedShippedOrder(long userId) {
        var buyer = ctx.getCustomerDao().findAll(true).get(0);
        var pkg = ctx.getPackageDao().findByFilter(PackageFilter.empty()).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK).findFirst().orElseThrow();
        long id = ctx.getOrderService().createOrder(buyer.id(), "EUR", null, userId).id();
        ctx.getOrderService().addPackageToOrder(id, pkg.id(), BigDecimal.TEN, userId);
        return ctx.getOrderService().shipOrder(id, userId);
    }

    @Test
    void onlyASuperAdminChangesTheCompanyTreatment() {
        signIn("admin");
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> ctx.getInvoiceService().setVatTreatment(VatTreatment.SMALL_BUSINESS));
        assertEquals("error.invoice.vat_treatment_denied", ((LocalizedError) refused).messageKey());
        assertEquals(VatTreatment.NORMAL, ctx.getFinanceConfigDao().vatTreatment());

        signIn("superadmin");
        ctx.getInvoiceService().setVatTreatment(VatTreatment.SMALL_BUSINESS);
        assertEquals(VatTreatment.SMALL_BUSINESS, ctx.getFinanceConfigDao().vatTreatment());
    }

    @Test
    void salesInvoicesStartWithTheCompanyTreatmentAndOneMayDiffer() {
        assertEquals("HU-27", ctx.getFinanceConfigDao().resolveSalesTaxType("HU").code());
        signIn("superadmin");
        ctx.getInvoiceService().setVatTreatment(VatTreatment.MARGIN_SCHEME);
        assertEquals("MARGIN-0", ctx.getFinanceConfigDao().resolveSalesTaxType("AT").code());
        assertEquals("HU-27", ctx.getFinanceConfigDao().resolveDefaultTaxTypeForCountry("HU").code(),
                "a supplier's invoice is not governed by our treatment");

        long manager = signIn("manager");
        Order order = uninvoicedShippedOrder(manager);
        Invoice invoice = ctx.getInvoiceService().ensureInvoiceForOrder(order.id(), (TaxType) null, manager);
        assertEquals("MARGIN-0", invoice.effectiveTaxTypeCode());
        assertEquals(0, BigDecimal.ZERO.compareTo(invoice.vatAmount()));
        assertEquals(0, invoice.netAmount().compareTo(invoice.grossAmount()));
    }

    @Test
    void anyoneWhoInvoicesMayChooseAnotherVatTypeForOneInvoice() {
        signIn("superadmin");
        ctx.getInvoiceService().setVatTreatment(VatTreatment.SMALL_BUSINESS);

        long manager = signIn("manager");
        Order order = uninvoicedShippedOrder(manager);
        TaxType normal = ctx.getFinanceConfigDao().findTaxTypeByCode("HU-27").orElseThrow();
        Invoice invoice = ctx.getInvoiceService().ensureInvoiceForOrder(order.id(), normal, manager);
        assertEquals("HU-27", invoice.effectiveTaxTypeCode());
        assertEquals(1, invoice.vatAmount().signum());
    }

    @Test
    void theInvoiceStatesTheWordingForItsVatCase() {
        assertEquals("Különbözet szerinti szabályozás – használt cikkek",
                InvoicePdfExporter.zeroRateNote(VatTreatment.ofTaxCode("MARGIN-0"), "MARGIN-0")[0]);
        assertEquals("Alanyi adómentes",
                InvoicePdfExporter.zeroRateNote(VatTreatment.ofTaxCode("AAM-0"), "AAM-0")[0]);
        assertEquals("TAX CODE: EU-0 (0% VAT)",
                InvoicePdfExporter.zeroRateNote(VatTreatment.ofTaxCode("EU-0"), "EU-0")[0]);
    }
}
