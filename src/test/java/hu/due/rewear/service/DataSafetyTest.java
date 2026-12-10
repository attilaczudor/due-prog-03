package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.Customer;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.PackageFilter;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Data that should stay as somebody left it does: a price set to zero on purpose, a transaction that failed
 * half way, a weight the stocktake has to count, a profit figure, a statement sent to one partner.
 *
 * <p>Each test here is one of the audit's findings after pass 32, fixed in pass 36.
 */
class DataSafetyTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;
    private long userId;

    @BeforeEach
    void setUp() {
        ctx = open();
        var manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);
        userId = manager.id();
    }

    private AppContext open() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        return new AppContext(new DatabaseManager(tempDir.resolve("safety.db")),
                new AppPreferences(tempDir.resolve("app.properties")), i18n);
    }

    @Test
    void aGarmentPriceSetToZeroOnPurposeSurvivesARestart() throws Exception {
        // Zero means "price this garment by its grade". Every start used to put 4.50 EUR back.
        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (Statement st = conn.createStatement()) {
                st.execute("UPDATE garment_types SET price_eur_per_kg = '0', price_huf_per_kg = '0' WHERE code = 'TSH'");
            }
        });

        ctx = open();

        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT price_eur_per_kg, price_huf_per_kg FROM garment_types WHERE code = 'TSH'")) {
                assertTrue(rs.next());
                assertEquals(0, new BigDecimal(rs.getString(1)).signum(), "The EUR price came back after a restart");
                assertEquals(0, new BigDecimal(rs.getString(2)).signum(), "The HUF price came back after a restart");
            }
        });
    }

    @Test
    void anErrorHalfWayThroughATransactionLeavesNothingBehind() throws Exception {
        assertThrows(AssertionError.class, () -> ctx.getDatabaseManager().runInTransaction(conn -> {
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT INTO app_settings (setting_key, setting_value) VALUES ('test.half_written', 'x')");
            }
            throw new AssertionError("something that is not an Exception");
        }));

        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM app_settings WHERE setting_key = 'test.half_written'");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertEquals(0, rs.getInt(1), "Restoring auto-commit committed the half that was written");
            }
        });
    }

    @Test
    void aPackageWeighsWholeKilogramsOfAtLeastOne() {
        assertThrows(IllegalArgumentException.class, () -> InventoryService.requireWholeKilograms(new BigDecimal("10.5")));
        assertThrows(IllegalArgumentException.class, () -> InventoryService.requireWholeKilograms(new BigDecimal("0.9")));
        assertThrows(IllegalArgumentException.class, () -> InventoryService.requireWholeKilograms(BigDecimal.ZERO));
        assertDoesNotThrow(() -> InventoryService.requireWholeKilograms(new BigDecimal("1")));
        assertDoesNotThrow(() -> InventoryService.requireWholeKilograms(new BigDecimal("25.000")),
                "Trailing zeros are not a fraction of a kilogram");
    }

    @Test
    void aCountedWeightThatIsNotWholeKilogramsIsRefusedInWords() {
        var pkg = ctx.getPackageDao().findByFilter(PackageFilter.empty()).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK).findFirst().orElseThrow();
        var session = ctx.getStocktakeService().open(null, null, "Whole warehouse");

        var refused = assertThrows(IllegalArgumentException.class, () ->
                ctx.getStocktakeService().count(session.id(), pkg.qrCode(), new BigDecimal("12.3"), false, null));
        assertTrue(refused.getMessage().contains("whole number of kilograms"),
                "Not \"Rounding necessary\": " + refused.getMessage());
    }

    @Test
    void aDraftIsNeitherIncomeNorExpense() {
        Invoice draft = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Pontos Kft.", "11111111-2-07", "2400 Dunaújváros", "buyer@test.hu",
                "Sorted clothing", new BigDecimal("100"), "kg", new BigDecimal("400"),
                new BigDecimal("27"), "HU-27", "HUF", BusinessClock.today(),
                BusinessClock.today().plusDays(14), InvoiceStatus.DRAFT, userId);

        var summary = ctx.getInvoiceService().computeSummary(List.of(draft));

        var huf = summary.byCurrency().get("HUF");
        assertTrue(huf == null || huf.totalIncome().signum() == 0,
                "A draft that may never be issued was counted as income");
    }

    @Test
    void aStatementShowsOnlyThePartnerItIsFor() {
        List<Customer> buyers = ctx.getCustomerDao().findBuyers(true);
        Customer first = buyers.get(0);
        Customer second = buyers.get(1);
        // An invoice linked to the first partner but carrying the second one's name, as two partners called
        // the same thing would: it belongs on the first partner's statement only.
        Invoice linked = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, first.id(),
                second.name(), null, "", "", "Sorted clothing", new BigDecimal("10"), "kg",
                new BigDecimal("400"), new BigDecimal("27"), "HU-27", "HUF", BusinessClock.today(),
                BusinessClock.today().plusDays(14), InvoiceStatus.ISSUED, userId);

        assertFalse(ctx.getInvoiceDao().findByPartner(second.id(), second.name()).stream()
                        .anyMatch(invoice -> invoice.id() == linked.id()),
                "Another partner's invoice appeared on this partner's statement because the names matched");
        assertTrue(ctx.getInvoiceDao().findByPartner(first.id(), first.name()).stream()
                .anyMatch(invoice -> invoice.id() == linked.id()));
    }
}
