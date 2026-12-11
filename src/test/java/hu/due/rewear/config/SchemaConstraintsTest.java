package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies SQLite-level partial unique indexes (audit finding C8), flag/event-type/exact-decimal
 * {@code CHECK} constraints (audit finding C10), and idempotent rollback-safe upgrades of older workspaces.
 */
class SchemaConstraintsTest {

    @TempDir
    Path tempDir;

    private AppContext openDemo(String name) {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        AppContext ctx = new AppContext(
                new DatabaseManager(tempDir.resolve(name + ".db")),
                new AppPreferences(tempDir.resolve(name + ".properties")),
                i18n);
        var manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);
        return ctx;
    }

    @Test
    void partialUniqueIndexesEnforceSingleActiveYieldBaselineAndSingleResidueShare() throws SQLException {
        AppContext ctx = openDemo("yield-unique");
        long userId = ctx.getSession().requireCurrentUser().id();

        try (Connection conn = ctx.getDatabaseManager().getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("UPDATE grade_yield_baselines SET active = 0");

            stmt.executeUpdate("""
                    INSERT INTO grade_yield_baselines(name, period_from, period_to, processed_grams, active, captured_by, captured_at)
                    VALUES ('Baseline A', '2026-11-01', '2026-11-07', 100000, 1, %d, '2026-11-08T08:00:00Z')
                    """.formatted(userId));
            stmt.executeUpdate("""
                    INSERT INTO grade_yield_baselines(name, period_from, period_to, processed_grams, active, captured_by, captured_at)
                    VALUES ('Baseline B (inactive)', '2026-11-08', '2026-11-14', 100000, 0, %d, '2026-11-15T08:00:00Z')
                    """.formatted(userId));
            stmt.executeUpdate("""
                    INSERT INTO grade_yield_baselines(name, period_from, period_to, processed_grams, active, captured_by, captured_at)
                    VALUES ('Baseline C (inactive)', '2026-11-15', '2026-11-21', 100000, 0, %d, '2026-11-22T08:00:00Z')
                    """.formatted(userId));

            assertThrows(SQLException.class, () -> stmt.executeUpdate("""
                    INSERT INTO grade_yield_baselines(name, period_from, period_to, processed_grams, active, captured_by, captured_at)
                    VALUES ('Second Active', '2026-11-22', '2026-11-28', 100000, 1, %d, '2026-11-29T08:00:00Z')
                    """.formatted(userId)), "Only one active grade yield baseline may exist at a time");

            long baselineId;
            try (var rs = stmt.executeQuery("SELECT MAX(id) FROM grade_yield_baselines")) {
                assertTrue(rs.next());
                baselineId = rs.getLong(1);
            }
            stmt.executeUpdate("INSERT INTO grade_yield_baseline_shares(baseline_id, quality_grade_id, share_basis_points) VALUES ("
                    + baselineId + ", NULL, 500)");
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                            "INSERT INTO grade_yield_baseline_shares(baseline_id, quality_grade_id, share_basis_points) VALUES ("
                                    + baselineId + ", NULL, 250)"),
                    "Nullable residue share must not be duplicated within the same baseline");
        }
    }

    @Test
    void partialUniqueIndexEnforcesSingleLiveNavReportPerInvoiceAndOperation() throws SQLException {
        AppContext ctx = openDemo("nav-unique");
        long invoiceId = ctx.getInvoiceDao().findAll().get(0).id();

        try (Connection conn = ctx.getDatabaseManager().getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM nav_invoice_reports WHERE invoice_id = " + invoiceId);

            // Historical failed attempts and a single live report for the same operation are allowed.
            stmt.executeUpdate("""
                    INSERT INTO nav_invoice_reports(invoice_id, operation, state, created_at, updated_at)
                    VALUES (%1$d, 'CREATE', 'ERROR', '2026-12-01T08:00:00Z', '2026-12-01T08:00:00Z'),
                           (%1$d, 'CREATE', 'ABORTED', '2026-12-01T08:05:00Z', '2026-12-01T08:05:00Z'),
                           (%1$d, 'CREATE', 'PENDING', '2026-12-01T08:10:00Z', '2026-12-01T08:10:00Z')
                    """.formatted(invoiceId));

            // A different operation (ANNUL) for the same invoice is also allowed.
            stmt.executeUpdate("""
                    INSERT INTO nav_invoice_reports(invoice_id, operation, state, created_at, updated_at)
                    VALUES (%d, 'ANNUL', 'ANNUL_REQUESTED', '2026-12-01T08:15:00Z', '2026-12-01T08:15:00Z')
                    """.formatted(invoiceId));

            // A second live CREATE report for the same invoice must fail at the database level.
            assertThrows(SQLException.class, () -> stmt.executeUpdate("""
                    INSERT INTO nav_invoice_reports(invoice_id, operation, state, created_at, updated_at)
                    VALUES (%d, 'CREATE', 'SUBMITTED', '2026-12-01T08:20:00Z', '2026-12-01T08:20:00Z')
                    """.formatted(invoiceId)), "Only one live NAV report may exist per (invoice_id, operation)");
        }
    }

    @Test
    void singleActiveOrderInvoiceAndSingleCreditNoteGuardsRejectDuplicatesWhileAllowingReplacementAfterReversal() throws SQLException {
        AppContext ctx = openDemo("invoice-unique");
        long userId = ctx.getSession().requireCurrentUser().id();
        long customerId = ctx.getCustomerDao().findBuyers(true).get(0).id();
        Order order = ctx.getOrderService().createOrder(customerId, "Single invoice guard", userId);
        long pkgId = ctx.getPackageDao().findByFilter(
                new hu.due.rewear.model.PackageFilter(null, PackageStatus.IN_STOCK, null, null, null, null, null))
                .get(0).id();
        ctx.getOrderService().addPackageToOrder(order.id(), pkgId, new BigDecimal("5.00"), userId);
        ctx.getOrderService().shipOrder(order.id(), userId);
        Invoice first = ctx.getInvoiceService().ensureInvoiceForOrder(order.id(), userId);

        try (Connection conn = ctx.getDatabaseManager().getConnection();
             Statement stmt = conn.createStatement()) {
            // Duplicate open outgoing sales invoice for the same order must be refused.
            assertThrows(SQLException.class, () -> stmt.executeUpdate("""
                    INSERT INTO invoices(invoice_number, direction, category, order_id, partner_name, status,
                                         issue_date, due_date, net_amount, vat_rate, vat_amount, gross_amount, created_by, created_at)
                    VALUES ('DUP-OPEN-1', 'OUTGOING', 'WHOLESALE_SALES', %d, 'Buyer', 'ISSUED',
                            '2026-12-10', '2026-12-24', '50', 27, '13.5', '63.5', %d, '2026-12-10T08:00:00Z')
                    """.formatted(order.id(), userId)));

            // Marking first invoice PAID still prevents a second uncredited PAID sales invoice for the same order.
            ctx.getInvoiceService().changeStatus(first.id(), InvoiceStatus.PAID, userId);
            assertThrows(SQLException.class, () -> stmt.executeUpdate("""
                    INSERT INTO invoices(invoice_number, direction, category, order_id, partner_name, status,
                                         issue_date, due_date, net_amount, vat_rate, vat_amount, gross_amount, created_by, created_at)
                    VALUES ('DUP-PAID-1', 'OUTGOING', 'WHOLESALE_SALES', %d, 'Buyer', 'PAID',
                            '2026-12-10', '2026-12-24', '50', 27, '13.5', '63.5', %d, '2026-12-10T08:05:00Z')
                    """.formatted(order.id(), userId)));
        }

        // Reversing the PAID invoice creates a credit note; a second credit note for the same original must fail.
        Invoice creditNote = ctx.getInvoiceService().issueCreditNote(first.id(), userId);
        assertEquals(InvoiceStatus.PAID, ctx.getInvoiceDao().findById(first.id()).orElseThrow().status());
        try (Connection conn = ctx.getDatabaseManager().getConnection();
             Statement stmt = conn.createStatement()) {
            assertThrows(SQLException.class, () -> stmt.executeUpdate("""
                    INSERT INTO invoices(invoice_number, direction, category, order_id, partner_name, status,
                                         issue_date, due_date, net_amount, vat_rate, vat_amount, gross_amount,
                                         credit_for_invoice_id, created_by, created_at)
                    VALUES ('DUP-CN-1', 'INCOMING', 'CREDIT_NOTE', %d, 'Buyer', 'PAID',
                            '2026-12-10', '2026-12-10', '50', 27, '13.5', '63.5', %d, %d, '2026-12-10T08:10:00Z')
                    """.formatted(order.id(), first.id(), userId)));
        }

        // After the PAID original is reversed by its credit note, a replacement invoice for the order is allowed.
        Invoice replacement = ctx.getInvoiceService().ensureInvoiceForOrder(order.id(), userId);
        assertTrue(replacement.id() != first.id() && replacement.id() != creditNote.id());
        ctx.getInvoiceService().changeStatus(replacement.id(), InvoiceStatus.PAID, userId);
        assertEquals(InvoiceStatus.PAID, ctx.getInvoiceDao().findById(replacement.id()).orElseThrow().status());
    }

    @Test
    void checkConstraintsRejectInvalidFlagsEventTypesAndMalformedDecimalText() throws SQLException {
        AppContext ctx = openDemo("checks");
        long userId = ctx.getSession().requireCurrentUser().id();
        long invoiceId = ctx.getInvoiceDao().findAll().get(0).id();

        try (Connection conn = ctx.getDatabaseManager().getConnection();
             Statement stmt = conn.createStatement()) {
            long roleId;
            try (var rs = stmt.executeQuery("SELECT MIN(id) FROM roles")) {
                assertTrue(rs.next());
                roleId = rs.getLong(1);
            }
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                    "INSERT INTO role_module_permissions(role_id, module_code, enabled, updated_at) VALUES ("
                            + roleId + ", 'TEST_MOD', 2, '2026-12-10T08:00:00Z')"));

            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                    "INSERT INTO invoice_events(invoice_id, event_type, created_at) VALUES ("
                            + invoiceId + ", 'UNKNOWN_EVENT', '2026-12-10T08:00:00Z')"));
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                    "INSERT INTO invoice_events(invoice_id, event_type, from_status, to_status, created_at) VALUES ("
                            + invoiceId + ", 'ISSUED', 'BOGUS', 'ISSUED', '2026-12-10T08:00:00Z')"));

            long lotId;
            try (var rs = stmt.executeQuery("SELECT MIN(id) FROM purchase_lots")) {
                assertTrue(rs.next());
                lotId = rs.getLong(1);
            }
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                    "INSERT INTO purchase_lot_events(lot_id, event_type, created_by, created_at) VALUES ("
                            + lotId + ", 'INVALID', " + userId + ", '2026-12-10T08:00:00Z')"));

            stmt.executeUpdate("DELETE FROM nav_invoice_reports WHERE invoice_id = " + invoiceId);
            stmt.executeUpdate("INSERT INTO nav_invoice_reports(invoice_id, operation, state, created_at, updated_at) VALUES ("
                    + invoiceId + ", 'CREATE', 'PENDING', '2026-12-10T08:00:00Z', '2026-12-10T08:00:00Z')");
            long reportId;
            try (var rs = stmt.executeQuery("SELECT MAX(id) FROM nav_invoice_reports")) {
                assertTrue(rs.next());
                reportId = rs.getLong(1);
            }
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                    "INSERT INTO nav_report_events(report_id, to_state, created_at) VALUES ("
                            + reportId + ", 'BOGUS', '2026-12-10T08:00:00Z')"));

            // Malformed exact decimals must be rejected on non-negative and signed columns.
            long pkgId;
            try (var rs = stmt.executeQuery("SELECT MIN(id) FROM inventory_packages")) {
                assertTrue(rs.next());
                pkgId = rs.getLong(1);
            }
            for (String bad : List.of("abc", "", "12,50", "12.3.4", "12.", ".5", "1e5", "-5.0")) {
                assertThrows(SQLException.class, () -> stmt.executeUpdate(
                        "UPDATE inventory_packages SET weight_kg = '" + bad + "' WHERE id = " + pkgId),
                        "Expected rejection of bad weight_kg: " + bad);
            }

            long bankId;
            try (var rs = stmt.executeQuery("SELECT MIN(id) FROM bank_accounts")) {
                assertTrue(rs.next());
                bankId = rs.getLong(1);
            }
            // Valid negative and positive amounts pass signed CHECK; malformed strings fail.
            stmt.executeUpdate("INSERT INTO bank_transactions(account_id, booking_date, amount, counterparty, reference) VALUES ("
                    + bankId + ", '" + BusinessClock.today() + "', '-125.50', 'Utility', 'NEG-OK')");
            for (String bad : List.of("abc", "", "12,50", "--5", "-5-2", "12.3.4", "-")) {
                assertThrows(SQLException.class, () -> stmt.executeUpdate(
                        "INSERT INTO bank_transactions(account_id, booking_date, amount, counterparty, reference) VALUES ("
                                + bankId + ", '2026-12-10', '" + bad + "', 'Bad', 'BAD-DEC')"),
                        "Expected rejection of bad bank_transactions.amount: " + bad);
            }
        }
    }

    @Test
    void legacyDatabaseWithoutCheckConstraintsUpgradesIdempotentlyAndRollsBackOnCorruptData() throws Exception {
        String schema = Files.readString(Path.of("src/main/resources/db/schema.sql"));
        // Strip the CHECK clauses on role_module_permissions, invoice_events, and bank_transactions to emulate v2.
        String legacy = schema
                .replace("enabled     INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),",
                        "enabled     INTEGER NOT NULL DEFAULT 1,")
                .replace("    amount TEXT NOT NULL\n"
                        + "        CHECK ((CAST(amount AS TEXT) GLOB '[0-9]*' OR CAST(amount AS TEXT) GLOB '-[0-9]*') AND ltrim(CAST(amount AS TEXT), '-') NOT GLOB '*[^0-9.]*' AND CAST(amount AS TEXT) NOT GLOB '*.*.*' AND CAST(amount AS TEXT) NOT GLOB '*.' AND CAST(amount AS TEXT) NOT GLOB '--*'),",
                        "    amount TEXT NOT NULL,");

        // 1. Clean legacy DB upgrades idempotently and enforces constraints afterwards.
        DatabaseManager cleanDb = new DatabaseManager(tempDir.resolve("legacy-clean.db"));
        cleanDb.runInTransaction(conn -> {
            try (Statement stmt = conn.createStatement()) {
                for (String statement : SqlScript.statements(legacy)) {
                    stmt.execute(statement);
                }
            }
        });
        SchemaInitializer init = new SchemaInitializer(cleanDb);
        init.initialize();
        long pageAfterFirstUpgrade = tablePage(cleanDb, "bank_transactions");
        init.initialize();
        assertEquals(pageAfterFirstUpgrade, tablePage(cleanDb, "bank_transactions"),
                "Second startup must be a no-op once CHECK constraints are in place");

        try (Connection conn = cleanDb.getConnection(); Statement stmt = conn.createStatement()) {
            assertTrue(SchemaConstraintsMigration.isCanonical(conn));
            assertEquals(SchemaVersion.CURRENT, SchemaVersion.current(conn).orElseThrow());
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                    "INSERT INTO role_module_permissions(role_id, module_code, enabled, updated_at) VALUES ("
                            + "(SELECT MIN(id) FROM roles), 'UPGRADED_TEST', 9, '2026-12-10T08:00:00Z')"));
        }

        // 2. Corrupt legacy DB (non-numeric text in bank_transactions.amount) rolls back cleanly with no _new residue.
        DatabaseManager corruptDb = new DatabaseManager(tempDir.resolve("legacy-corrupt.db"));
        corruptDb.runInTransaction(conn -> {
            try (Statement stmt = conn.createStatement()) {
                for (String statement : SqlScript.statements(legacy)) {
                    stmt.execute(statement);
                }
                stmt.executeUpdate("INSERT INTO currencies(code, symbol, name_en, name_hu, decimal_places, active) VALUES ('EUR', '€', 'Euro', 'Euró', 2, 1)");
                stmt.executeUpdate("INSERT INTO bank_accounts(id, bank_name, account_name, account_reference, currency, opening_date, opening_balance) VALUES (1, 'Bank', 'Main', 'REF-1', 'EUR', '2026-01-01', '0')");
                stmt.executeUpdate("INSERT INTO bank_transactions(account_id, booking_date, amount, counterparty, reference) VALUES (1, '2026-12-01', 'not-a-number', 'Broken', 'CORRUPT-1')");
            }
        });

        assertThrows(DaoException.class, () -> new SchemaInitializer(corruptDb).initialize());
        try (Connection conn = corruptDb.getConnection(); Statement stmt = conn.createStatement()) {
            try (var rs = stmt.executeQuery("SELECT name FROM sqlite_schema WHERE name LIKE '%_new'")) {
                assertFalse(rs.next(), "Rolled-back migration must leave no temporary _new tables behind");
            }
            try (var rs = stmt.executeQuery("SELECT amount FROM bank_transactions WHERE reference = 'CORRUPT-1'")) {
                assertTrue(rs.next());
                assertEquals("not-a-number", rs.getString(1));
            }
        }
    }

    private static long tablePage(DatabaseManager db, String table) throws SQLException {
        try (Connection conn = db.getConnection();
             Statement stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT rootpage FROM sqlite_schema WHERE type = 'table' AND name = '" + table + "'")) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }
}
