package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;
import hu.due.rewear.dao.NavReportDao;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NavReportForeignKeyMigrationTest {

    @TempDir
    Path tempDir;

    @Test
    void anInvoiceWithANavReportCannotBeDeletedOrReplaced() throws SQLException {
        var db = new DatabaseManager(tempDir.resolve("fresh.db"));
        new SchemaInitializer(db).initialize();
        seedHistory(db);

        assertInvoiceDeletionIsRestricted(db);
    }

    @Test
    void anOlderDatabaseKeepsItsEntireReportingHistoryAndSequenceAfterRepeatedStartup() throws Exception {
        var db = createLegacyDatabase();
        var reports = new NavReportDao(db);
        var before = reports.findAll();
        var detail = reports.findEvents(15);
        var initializer = new SchemaInitializer(db);

        initializer.initialize();
        long upgradedPage = reportTablePage(db);
        initializer.initialize();

        assertEquals(upgradedPage, reportTablePage(db));
        assertEquals(before, reports.findAll());
        assertEquals(detail, reports.findEvents(15));
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            assertEquals("RESTRICT", deleteRule(conn));
            try (var rows = stmt.executeQuery("SELECT name FROM pragma_index_list('nav_invoice_reports') ORDER BY name")) {
                assertTrue(rows.next());
                assertEquals("idx_nav_reports_invoice", rows.getString(1));
                assertTrue(rows.next());
                assertEquals("idx_nav_reports_single_live", rows.getString(1));
                assertTrue(rows.next());
                assertEquals("idx_nav_reports_state", rows.getString(1));
                assertFalse(rows.next());
            }
            try (var rows = stmt.executeQuery("PRAGMA foreign_key_check")) {
                assertFalse(rows.next());
            }
            try (var rows = stmt.executeQuery("""
                    INSERT INTO nav_invoice_reports(invoice_id,operation,state,created_at,updated_at)
                    VALUES (10,'MODIFY','PENDING','2026-12-09T08:00:00Z','2026-12-09T08:00:00Z') RETURNING id
                    """)) {
                assertTrue(rows.next());
                assertEquals(501, rows.getLong(1));
            }
        }
        assertInvoiceDeletionIsRestricted(db);
    }

    @Test
    void aFailedForeignKeyCheckRollsBackTheReportingHistoryRebuild() throws Exception {
        var db = createLegacyDatabase();
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("PRAGMA foreign_keys = OFF");
            stmt.executeUpdate("""
                    INSERT INTO nav_report_events(report_id,to_state,created_at)
                    VALUES (999,'ERROR','2026-12-09T08:00:00Z')
                    """);
        }

        var refusal = assertThrows(DaoException.class, () -> new SchemaInitializer(db).initialize());
        assertTrue(refusal.getCause().getMessage().contains("nav_report_events"));
        assertEquals(1, new NavReportDao(db).findEvents(15).size());
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            assertEquals("CASCADE", deleteRule(conn));
            try (var rows = stmt.executeQuery("SELECT seq FROM sqlite_sequence WHERE name='nav_invoice_reports'")) {
                assertTrue(rows.next());
                assertEquals(500, rows.getLong(1));
            }
            try (var rows = stmt.executeQuery("SELECT name FROM sqlite_schema WHERE name='nav_invoice_reports_new'")) {
                assertFalse(rows.next());
            }
        }
    }

    private DatabaseManager createLegacyDatabase() throws Exception {
        var db = new DatabaseManager(tempDir.resolve("legacy.db"));
        String schema = Files.readString(Path.of("src/main/resources/db/schema.sql"));
        String legacy = schema.replace("invoice_id INTEGER NOT NULL REFERENCES invoices(id) ON DELETE RESTRICT,",
                "invoice_id INTEGER NOT NULL REFERENCES invoices(id) ON DELETE CASCADE,");
        db.runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                for (String sql : SqlScript.statements(legacy)) stmt.execute(sql);
            }
            assertEquals("CASCADE", deleteRule(conn));
        });
        seedHistory(db);
        return db;
    }

    private static void seedHistory(DatabaseManager db) {
        db.runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("INSERT INTO roles(code,name) VALUES ('FIXTURE','Fixture')");
                stmt.executeUpdate("""
                        INSERT INTO users(id,username,password_hash,full_name,role_id,created_at)
                        VALUES (1,'fixture','fixture','Fixture',(SELECT id FROM roles WHERE code='FIXTURE'),'2026-12-09T08:00:00Z')
                        """);
                stmt.executeUpdate("""
                        INSERT INTO invoices(id,invoice_number,direction,category,partner_name,status,issue_date,due_date,created_by,created_at)
                        VALUES (10,'FIXTURE-10','OUTGOING','WHOLESALE_SALES','Fixture','ISSUED','2026-12-09','2026-12-09',1,'2026-12-09T08:00:00Z'),
                               (11,'FIXTURE-11','OUTGOING','WHOLESALE_SALES','Fixture','DRAFT','2026-12-09','2026-12-09',1,'2026-12-09T08:00:00Z')
                        """);
                stmt.executeUpdate("""
                        INSERT INTO nav_invoice_reports(id,invoice_id,operation,state,request_id,transaction_id,created_at,updated_at)
                        VALUES (15,10,'CREATE','DONE','fixture-request','fixture-transaction','2026-12-09T08:00:00Z','2026-12-09T08:00:00Z'),
                               (500,10,'MODIFY','ERROR',NULL,NULL,'2026-12-09T08:00:00Z','2026-12-09T08:00:00Z')
                        """);
                stmt.executeUpdate("DELETE FROM nav_invoice_reports WHERE id=500");
                stmt.executeUpdate("""
                        INSERT INTO nav_report_events(report_id,from_state,to_state,detail,created_by,created_at)
                        VALUES (15,'SUBMITTED','DONE','Fixture response',1,'2026-12-09T08:00:00Z')
                        """);
            }
        });
    }

    private static void assertInvoiceDeletionIsRestricted(DatabaseManager db) throws SQLException {
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            assertThrows(SQLException.class, () -> stmt.executeUpdate("DELETE FROM invoices WHERE id IN (10,11)"));
            assertThrows(SQLException.class, () -> stmt.executeUpdate("""
                    INSERT OR REPLACE INTO invoices(id,invoice_number,direction,category,partner_name,issue_date,due_date,created_by,created_at)
                    SELECT id,invoice_number,direction,category,partner_name,issue_date,due_date,created_by,created_at
                    FROM invoices WHERE id=10
                    """));
            try (var rows = stmt.executeQuery("SELECT id FROM invoices ORDER BY id")) {
                assertTrue(rows.next());
                assertEquals(10, rows.getLong(1));
                assertTrue(rows.next());
                assertEquals(11, rows.getLong(1));
                assertFalse(rows.next());
            }
            assertEquals(1, stmt.executeUpdate("DELETE FROM invoices WHERE id=11"));
        }
        var reports = new NavReportDao(db);
        var retained = reports.findById(15).orElseThrow();
        assertEquals(10, retained.invoiceId());
        assertEquals("fixture-transaction", retained.transactionId());
        assertEquals(1, reports.findEvents(15).size());
    }

    private static long reportTablePage(DatabaseManager db) throws SQLException {
        try (var conn = db.getConnection(); var stmt = conn.createStatement();
             var row = stmt.executeQuery("SELECT rootpage FROM sqlite_schema WHERE name='nav_invoice_reports'")) {
            assertTrue(row.next());
            return row.getLong(1);
        }
    }

    private static String deleteRule(Connection conn) throws SQLException {
        try (var stmt = conn.createStatement(); var row = stmt.executeQuery("PRAGMA foreign_key_list(nav_invoice_reports)")) {
            assertTrue(row.next());
            return row.getString("on_delete");
        }
    }
}
