package hu.due.rewear.dao;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.SchemaInitializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FinanceConfigDaoTest {

    @TempDir
    Path tempDir;

    private DatabaseManager db;
    private FinanceConfigDao finance;

    @BeforeEach
    void startEmptyWorkspace() {
        db = new DatabaseManager(tempDir.resolve("finance.db"));
        new SchemaInitializer(db).initialize();
        finance = new FinanceConfigDao(db);
    }

    @Test
    void aPartnerPreferenceProtectsTheCurrencyCodeAndAllowsDeactivation() {
        long id = currency();
        db.runInTransaction(conn -> insertPartner(conn, " gbp "));

        assertThrows(IllegalStateException.class, () -> finance.deleteCurrency(id));
        assertTrue(finance.isCurrencyReferenced(" gbp "));
        assertThrows(IllegalStateException.class, () -> renameCurrency(id));
        assertTrue(finance.findCurrencyByCode("CHF").isEmpty());

        finance.updateCurrency(id, " gbp ", "Pound sterling", "Font sterling", "£", 2, false);
        var saved = finance.findCurrencyByCode("GBP").orElseThrow();
        assertEquals("Pound sterling", saved.nameEn());
        assertFalse(saved.active());
    }

    @Test
    void aPurchaseLotProtectsItsCurrencyWithoutAnInvoiceOrPartner() {
        long id = currency();
        db.runInTransaction(conn -> {
            insertFinanceUser(conn);
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        INSERT INTO purchase_lots(reference,origin_country,collection_channel,currency,
                            gross_weight_kg,net_weight_kg,received_by,received_on,created_at,updated_at)
                        VALUES ('LOT-1','GB','COMMERCIAL_PURCHASE','gbp','50','45',1,'2026-12-09',
                            '2026-12-09T08:00:00Z','2026-12-09T08:00:00Z')
                        """);
            }
        });

        assertTrue(finance.isCurrencyReferenced("GBP"));
        assertThrows(IllegalStateException.class, () -> finance.deleteCurrency(id));
        assertThrows(IllegalStateException.class, () -> renameCurrency(id));
        assertEquals(id, finance.findCurrencyByCode("GBP").orElseThrow().id());
    }

    @Test
    void aConfiguredIbanKeepsItsCurrencyAndClearingItAllowsEditingTheCode() {
        long id = currency();
        var settings = new SettingsDao(db);
        String key = SettingsDao.PREFIX_COMPANY_IBAN + "GBP";
        settings.set(key, "GB00 FIXTURE");

        assertTrue(finance.isCurrencyReferenced("GBP"));
        assertThrows(IllegalStateException.class, () -> renameCurrency(id));
        assertThrows(IllegalStateException.class, () -> finance.deleteCurrency(id));

        settings.set(key, "");
        assertFalse(finance.isCurrencyReferenced("GBP"));
        renameCurrency(id);
        assertEquals(id, finance.findCurrencyByCode("CHF").orElseThrow().id());
        finance.deleteCurrency(id);
        assertTrue(finance.findCurrencyByCode("CHF").isEmpty());
    }

    @Test
    void anInvoiceProtectsItsTaxCodeAndCanStillUseAnInactiveDefinition() {
        var rate = new BigDecimal("8");
        long id = finance.insertTaxType("T8", "Fixture tax", "Tesztadó", rate, "ANY");
        db.runInTransaction(conn -> {
            insertFinanceUser(conn);
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        INSERT INTO invoices(invoice_number,direction,category,partner_name,issue_date,
                            due_date,tax_type_code,created_by,created_at)
                        VALUES ('INV-1','OUTGOING','WHOLESALE_SALES','Buyer','2026-12-09',
                            '2026-12-09',' t8 ',1,'2026-12-09T08:00:00Z')
                        """);
            }
        });

        assertThrows(IllegalStateException.class, () -> finance.deleteTaxType(id));
        assertTrue(finance.isTaxTypeReferenced("T8"));
        assertThrows(IllegalStateException.class,
                () -> finance.updateTaxType(id, "T9", "Fixture tax", "Tesztadó", rate, "ANY", true));
        finance.updateTaxType(id, "t8", "Fixture tax", "Tesztadó", rate, "ANY", false);
        assertFalse(finance.findTaxTypeByCode("T8").orElseThrow().active());

        long unused = finance.insertTaxType("OTHER", "Other", "Egyéb", rate, "ANY");
        finance.updateTaxType(unused, "OTHER2", "Other", "Egyéb", rate, "ANY", true);
        assertEquals(unused, finance.findTaxTypeByCode("OTHER2").orElseThrow().id());
        finance.deleteTaxType(unused);
        assertTrue(finance.findTaxTypeByCode("OTHER2").isEmpty());
    }

    @Test
    void deletionWaitsForAnotherWriterAndUsesItsCommittedReference() throws Exception {
        long id = currency();
        var executor = Executors.newSingleThreadExecutor();
        try (var writer = db.getConnection()) {
            writer.setAutoCommit(false);
            insertPartner(writer, "GBP");
            var started = new CountDownLatch(1);
            var deletion = executor.submit(() -> {
                started.countDown();
                finance.deleteCurrency(id);
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> deletion.get(200, TimeUnit.MILLISECONDS));
            writer.commit();

            var refusal = assertThrows(ExecutionException.class, () -> deletion.get(5, TimeUnit.SECONDS));
            var reference = assertInstanceOf(FinanceConfigDao.ReferencedCodeException.class, refusal.getCause());
            assertEquals("GBP", reference.code());
            assertEquals(id, finance.findCurrencyByCode("GBP").orElseThrow().id());
        } finally {
            executor.shutdownNow();
        }
    }

    private long currency() {
        return finance.insertCurrency("GBP", "British pound", "Angol font", "£", 2);
    }

    private void renameCurrency(long id) {
        finance.updateCurrency(id, "CHF", "Swiss franc", "Svájci frank", "Fr", 2, true);
    }

    private static void insertPartner(Connection conn, String currency) throws SQLException {
        try (var stmt = conn.prepareStatement("""
                INSERT INTO customers(name,preferred_currency,created_at)
                VALUES ('Fixture partner',?,'2026-12-09T08:00:00Z')
                """)) {
            stmt.setString(1, currency);
            stmt.executeUpdate();
        }
    }

    private static void insertFinanceUser(Connection conn) throws SQLException {
        try (var stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    INSERT INTO users(id,username,password_hash,full_name,role_id,created_at)
                    VALUES (1,'fixture','fixture','Finance Fixture',(SELECT MIN(id) FROM roles),'2026-12-09T08:00:00Z')
                    """);
        }
    }
}
