package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;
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

class TableRebuildTest {

    @TempDir
    Path tempDir;

    @Test
    void canonicalRebuildKeepsLegacyPurchaseProvenanceAndNavExemptionValues() throws Exception {
        String schema = schema();
        String oldSchema = schema.replace("    nav_vat_exemption_case TEXT,\n", "")
                .replace("    nav_vat_exemption_reason TEXT,\n", "")
                .replace("    purchase_lot_id INTEGER REFERENCES purchase_lots(id),\n", "");
        DatabaseManager db = new DatabaseManager(tempDir.resolve("legacy-fields.db"));
        db.runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                for (String sql : SqlScript.statements(oldSchema)) {
                    stmt.execute(sql);
                }
            }
        });
        new SchemaInitializer(db).initialize();
        db.runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                insertUsers(conn);
                stmt.executeUpdate("""
                        INSERT INTO purchase_lots(id,reference,origin_country,collection_channel,gross_weight_kg,
                            net_weight_kg,received_by,received_on,created_at,updated_at)
                        VALUES (7,'LOT-7','HU','COMMERCIAL_PURCHASE','50','45',1,'2026-12-09',
                            '2026-12-09T08:00:00Z','2026-12-09T08:00:00Z')
                        """);
                stmt.executeUpdate("""
                        INSERT INTO sorting_raw_lots(id,reference,received_grams,available_grams,received_by,
                            received_at,purchase_lot_id)
                        VALUES (9,'RAW-9',45000,45000,1,'2026-12-09T08:00:00Z',7)
                        """);
                stmt.executeUpdate("""
                        UPDATE tax_types SET nav_vat_exemption_case = 'EAM', nav_vat_exemption_reason = 'Fixture reason'
                        WHERE code = 'EXPORT-0'
                        """);
                SortingRosterMigration.rebuild(conn, schema, "sorting_raw_lots");
                SortingRosterMigration.rebuild(conn, schema, "tax_types");
            }
        });

        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            try (var row = stmt.executeQuery("SELECT purchase_lot_id FROM sorting_raw_lots WHERE id = 9")) {
                assertTrue(row.next());
                assertEquals(7, row.getInt(1));
            }
            try (var row = stmt.executeQuery("SELECT nav_vat_exemption_case,nav_vat_exemption_reason FROM tax_types WHERE code = 'EXPORT-0'")) {
                assertTrue(row.next());
                assertEquals("EAM", row.getString(1));
                assertEquals("Fixture reason", row.getString(2));
            }
            assertThrows(SQLException.class,
                    () -> stmt.executeUpdate("UPDATE sorting_raw_lots SET purchase_lot_id = 200 WHERE id = 9"));
        }
    }

    @Test
    void stoppingAnUnexpectedColumnDropRollsBackTheEntireRosterMigration() throws Exception {
        DatabaseManager db = legacyRoster(true);
        var exception = assertThrows(DaoException.class, () -> new SortingRosterMigration(db).upgrade(schema()));
        String detail = exception.getCause().getMessage();
        assertTrue(detail.contains("sorting_requests"), detail);
        assertTrue(detail.contains("legacy_note"), detail);
        assertTrue(detail.contains("legacy_weight"), detail);

        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            try (var row = stmt.executeQuery("SELECT helper_id,legacy_note,legacy_weight FROM sorting_requests WHERE id = 4")) {
                assertTrue(row.next());
                assertEquals(2, row.getInt(1));
                assertEquals("Keep this instruction", row.getString(2));
                assertEquals(1000, row.getInt(3));
            }
            try (var row = stmt.executeQuery("SELECT helper_id FROM sorting_teams WHERE id = 3")) {
                assertTrue(row.next());
                assertEquals(2, row.getInt(1));
            }
            try (var row = stmt.executeQuery("SELECT * FROM sorting_team_helpers UNION ALL SELECT * FROM sorting_request_helpers")) {
                assertFalse(row.next(), "A rejected upgrade must leave both new assignments empty");
            }
            try (var row = stmt.executeQuery("SELECT name FROM sqlite_master WHERE name LIKE 'sorting_%_new'")) {
                assertFalse(row.next(), "The replacement table is rolled back with the preceding rebuild");
            }
        }
    }

    @Test
    void rosterRebuildRemovesOnlyTheHelperColumnsThatHaveBeenCopiedToAssignmentTables() throws Exception {
        DatabaseManager db = legacyRoster(false);
        var migration = new SortingRosterMigration(db);
        migration.upgrade(schema());
        migration.upgrade(schema());

        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            try (var row = stmt.executeQuery("SELECT helper_id FROM sorting_team_helpers WHERE team_id = 3")) {
                assertTrue(row.next());
                assertEquals(2, row.getInt(1));
                assertFalse(row.next());
            }
            try (var row = stmt.executeQuery("SELECT helper_id FROM sorting_request_helpers WHERE request_id = 4")) {
                assertTrue(row.next());
                assertEquals(2, row.getInt(1));
                assertFalse(row.next());
            }
            assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT helper_id FROM sorting_teams"));
            assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT helper_id FROM sorting_requests"));
            try (var row = stmt.executeQuery("PRAGMA foreign_key_check")) {
                assertFalse(row.next());
            }
        }
    }

    @Test
    void rebuildRequiresATransactionAndCopiesOnlyWritableColumns() throws Exception {
        String schema = """
                CREATE TABLE IF NOT EXISTS fixture (
                    id INTEGER PRIMARY KEY,
                    text_value TEXT NOT NULL,
                    derived TEXT AS (upper(text_value)) STORED,
                    new_value TEXT NOT NULL DEFAULT 'a;b'
                );
                """;
        DatabaseManager db = new DatabaseManager(tempDir.resolve("generated.db"));
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE fixture (ID INTEGER PRIMARY KEY, text_value TEXT NOT NULL,
                        derived TEXT AS (upper(text_value)) STORED)
                    """);
            stmt.executeUpdate("INSERT INTO fixture (ID, text_value) VALUES (10, 'fixture')");
            var refusal = assertThrows(SQLException.class, () -> SortingRosterMigration.rebuild(conn, schema, "fixture"));
            assertTrue(refusal.getMessage().contains("requires a transaction"));
        }

        db.runInTransaction(conn -> SortingRosterMigration.rebuild(conn, schema, "fixture"));
        try (var conn = db.getConnection(); var stmt = conn.createStatement();
             var row = stmt.executeQuery("SELECT id, text_value, derived, new_value FROM fixture")) {
            assertTrue(row.next());
            assertEquals(10, row.getInt(1));
            assertEquals("fixture", row.getString(2));
            assertEquals("FIXTURE", row.getString(3));
            assertEquals("a;b", row.getString(4));
        }
    }

    private DatabaseManager legacyRoster(boolean withExtraColumns) {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("old-roster.db"));
        new SchemaInitializer(db).initialize();
        db.runInTransaction(conn -> {
            insertUsers(conn);
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("ALTER TABLE sorting_teams ADD COLUMN helper_id INTEGER REFERENCES users(id)");
                stmt.executeUpdate("ALTER TABLE sorting_requests ADD COLUMN helper_id INTEGER REFERENCES users(id)");
                stmt.executeUpdate("""
                        INSERT INTO warehouse_locations(id,code,zone,aisle,shelf,location_type,max_capacity_kg)
                        VALUES (1,'ST-FIXTURE','OP','01','01','OPERATOR_STATION','100')
                        """);
                stmt.executeUpdate("INSERT INTO sorting_teams(id,name,driver_id,station_id,helper_id) VALUES (3,'Fixture',1,1,2)");
                stmt.executeUpdate("""
                        INSERT INTO sorting_requests(id,sorter_id,team_id,driver_id,station_id,target_grams,requested_at,helper_id)
                        VALUES (4,1,3,1,1,1000,'2026-12-09T08:00:00Z',2)
                        """);
                if (withExtraColumns) {
                    stmt.executeUpdate("ALTER TABLE sorting_requests ADD COLUMN legacy_note TEXT");
                    stmt.executeUpdate("ALTER TABLE sorting_requests ADD COLUMN legacy_weight INTEGER AS (target_grams) VIRTUAL");
                    stmt.executeUpdate("UPDATE sorting_requests SET legacy_note = 'Keep this instruction' WHERE id = 4");
                }
            }
        });
        return db;
    }

    private static void insertUsers(Connection conn) throws SQLException {
        try (var stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    INSERT INTO users(id,username,password_hash,full_name,role_id,created_at)
                    VALUES (1,'driver-fixture','fixture','Driver Fixture',(SELECT MIN(id) FROM roles),'2026-12-09T08:00:00Z'),
                           (2,'helper-fixture','fixture','Helper Fixture',(SELECT MIN(id) FROM roles),'2026-12-09T08:00:00Z')
                    """);
        }
    }

    private static String schema() throws java.io.IOException {
        return Files.readString(Path.of("src/main/resources/db/schema.sql"));
    }
}
