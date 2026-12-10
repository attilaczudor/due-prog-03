package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;
import hu.due.rewear.service.BackupService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AssignmentConstraintsMigrationTest {
    @TempDir
    Path tempDir;

    @Test
    void aRestoredLegacyWorkspaceKeepsItsRowsObjectsAndIdentityOnTwoStarts() throws Exception {
        var legacy = legacyWorkspace();
        var legacyBytes = Files.readAllBytes(legacy.getDatabasePath());
        var restored = new DatabaseManager(tempDir.resolve("restored.db"));
        new SchemaInitializer(restored).initialize();
        new BackupService(restored).restoreDatabase(legacy.getDatabasePath());

        var initializer = new SchemaInitializer(restored);
        initializer.initialize();
        var rootPages = tablePages(restored);
        initializer.initialize();

        assertArrayEquals(legacyBytes, Files.readAllBytes(legacy.getDatabasePath()));
        assertEquals(rootPages, tablePages(restored));
        try (var conn = restored.getConnection(); var stmt = conn.createStatement()) {
            assertConstraints(conn);
            assertEquals(SchemaVersion.CURRENT, scalar(stmt, "SELECT MAX(version) FROM schema_versions"));
            assertEquals(2, SchemaVersion.history(conn).size());
            assertNotNull(SchemaVersion.history(conn).get(1).appliedAt());
            assertEquals(1, scalar(stmt, """
                    SELECT COUNT(*) FROM invoices i JOIN orders o ON i.order_id=o.id
                    JOIN customers c ON o.customer_id=c.id JOIN users u ON o.created_by=u.id
                    WHERE i.id=51 AND o.id=41 AND c.id=31 AND u.id=21
                      AND c.partner_type='BOTH' AND o.assigned_forklift_id=22 AND o.dispatch_location_id=12
                      AND u.assigned_station_id=11
                    """));
            assertEquals(3, scalar(stmt, """
                    SELECT COUNT(*) FROM sqlite_sequence
                    WHERE (name='users' AND seq=910) OR (name='customers' AND seq=920) OR (name='orders' AND seq=930)
                    """));
            assertEquals(3, scalar(stmt, """
                    SELECT COUNT(*) FROM sqlite_schema WHERE name IN
                    ('idx_orders_customer','idx_orders_status','fixture_customer_name')
                    """));
            assertEquals(1, scalar(stmt, "SELECT COUNT(*) FROM change_log WHERE table_name='orders' AND row_id=41"));
            try (var row = stmt.executeQuery("PRAGMA foreign_key_check")) {
                assertFalse(row.next());
            }

            stmt.executeUpdate("UPDATE orders SET order_number='UPGRADED' WHERE id=41");
            assertEquals(1, scalar(stmt, """
                    SELECT COUNT(*) FROM app_settings WHERE setting_key='fixture.order' AND setting_value='UPGRADED'
                    """));
            assertEquals(2, scalar(stmt, "SELECT COUNT(*) FROM change_log WHERE table_name='orders' AND row_id=41"));
            stmt.executeUpdate("DELETE FROM users WHERE id=22");
            stmt.executeUpdate("DELETE FROM warehouse_locations WHERE id IN (11,12)");
            assertEquals(1, scalar(stmt, """
                    SELECT COUNT(*) FROM orders JOIN users ON users.id=orders.created_by WHERE orders.id=41
                      AND assigned_forklift_id IS NULL AND dispatch_location_id IS NULL AND assigned_station_id IS NULL
                    """));
            assertThrows(SQLException.class,
                    () -> stmt.executeUpdate("UPDATE customers SET partner_type='OTHER' WHERE id=31"));
        }
    }

    @Test
    void invalidLegacyValuesRefuseStartupAndRestoreBeforeChangingEitherDatabase() throws Exception {
        var legacy = legacyWorkspace();
        var live = new DatabaseManager(tempDir.resolve("live.db"));
        new SchemaInitializer(live).initialize();
        var liveBytes = Files.readAllBytes(live.getDatabasePath());
        var backups = new BackupService(live);

        checkRefusal(legacy, backups, """
                UPDATE users SET assigned_station_id=900 WHERE id=21
                """, "users row 21 has assigned_station_id=900");
        execute(legacy, "UPDATE users SET assigned_station_id=11 WHERE id=21");
        checkRefusal(legacy, backups, """
                UPDATE orders SET assigned_forklift_id=900 WHERE id=41
                """, "orders row 41 has assigned_forklift_id=900");
        execute(legacy, "UPDATE orders SET assigned_forklift_id=22 WHERE id=41");
        checkRefusal(legacy, backups, """
                UPDATE orders SET dispatch_location_id=900 WHERE id=41
                """, "orders row 41 has dispatch_location_id=900");
        execute(legacy, "UPDATE orders SET dispatch_location_id=12 WHERE id=41");
        checkRefusal(legacy, backups, """
                UPDATE customers SET partner_type='OTHER' WHERE id=31
                """, "Customer row 31 has unsupported partner_type=OTHER");

        assertArrayEquals(liveBytes, Files.readAllBytes(live.getDatabasePath()));
    }

    @Test
    void unfamiliarColumnsRefuseStartupAndRestoreBeforeAnyRebuild() throws Exception {
        var legacy = legacyWorkspace();
        var live = new DatabaseManager(tempDir.resolve("live.db"));
        new SchemaInitializer(live).initialize();
        byte[] liveBytes = Files.readAllBytes(live.getDatabasePath());

        execute(legacy, "ALTER TABLE orders ADD COLUMN site_note TEXT");
        checkRefusal(legacy, new BackupService(live), "UPDATE orders SET site_note='Keep this' WHERE id=41",
                "orders would discard columns: site_note");
        assertArrayEquals(liveBytes, Files.readAllBytes(live.getDatabasePath()));
    }

    @Test
    void aVersionOlderThanTheAssignmentColumnsAddsThemWithConstraintsInPlace() throws Exception {
        var db = new DatabaseManager(tempDir.resolve("pre-assignments.db"));
        createDatabase(db, legacySchema()
                .replace("    assigned_station_id INTEGER,\n", "")
                .replace("    assigned_forklift_id INTEGER,\n", "")
                .replace("    dispatch_location_id INTEGER,\n", "")
                .replace("    partner_type TEXT NOT NULL DEFAULT 'CUSTOMER',\n", ""));
        var before = tablePages(db);

        new SchemaInitializer(db).initialize();

        assertEquals(before, tablePages(db));
        try (var conn = db.getConnection()) {
            assertConstraints(conn);
            assertNotNull(SchemaVersion.history(conn).get(0).appliedAt());
        }
    }

    private static void checkRefusal(DatabaseManager source, BackupService backups, String damage, String message)
            throws Exception {
        execute(source, damage);
        byte[] before = Files.readAllBytes(source.getDatabasePath());
        var startup = assertThrows(DaoException.class, () -> new SchemaInitializer(source).initialize());
        assertTrue(startup.getMessage().contains(message), startup.getMessage());
        var restore = assertThrows(IOException.class, () -> backups.restoreDatabase(source.getDatabasePath()));
        assertTrue(restore.getMessage().contains(message), restore.getMessage());
        assertArrayEquals(before, Files.readAllBytes(source.getDatabasePath()));
    }

    private DatabaseManager legacyWorkspace() throws Exception {
        var legacy = new DatabaseManager(tempDir.resolve("legacy.db"));
        createDatabase(legacy, legacySchema());
        legacy.runInTransaction(conn -> {
            DeviceRegistry.registerThisInstallation(conn);
            ChangeLog.install(conn);
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("INSERT INTO roles(id,code,name) VALUES (9,'FIXTURE','Fixture')");
                stmt.executeUpdate("""
                        INSERT INTO warehouse_locations(id,code,zone,aisle,shelf,location_type,max_capacity_kg)
                        VALUES (11,'STATION','A','1','1','OPERATOR_STATION','100'),
                               (12,'DOCK','D','1','1','DISPATCH_ZONE','100')
                        """);
                stmt.executeUpdate("""
                        INSERT INTO users(id,username,password_hash,full_name,role_id,assigned_station_id,created_at)
                        VALUES (21,'operator-fixture','fixture','Operator',9,11,'2026-12-09T08:00:00Z'),
                               (22,'driver-fixture','fixture','Driver',9,NULL,'2026-12-09T08:00:00Z')
                        """);
                stmt.executeUpdate("""
                        INSERT INTO customers(id,name,partner_type,created_at)
                        VALUES (31,'Both types','BOTH','2026-12-09T08:00:00Z')
                        """);
                stmt.executeUpdate("""
                        INSERT INTO orders(id,order_number,customer_id,created_by,assigned_forklift_id,dispatch_location_id,created_at)
                        VALUES (41,'LEGACY',31,21,22,12,'2026-12-09T08:00:00Z')
                        """);
                stmt.executeUpdate("""
                        INSERT INTO invoices(id,invoice_number,order_id,direction,category,partner_name,issue_date,due_date,created_by,created_at)
                        VALUES (51,'LEGACY-INV',41,'OUTGOING','WHOLESALE_SALES','Both types',
                                '2026-12-09','2026-12-09',21,'2026-12-09T08:00:00Z')
                        """);
                stmt.executeUpdate("""
                        UPDATE sqlite_sequence SET seq=CASE name WHEN 'users' THEN 910 WHEN 'customers' THEN 920 ELSE 930 END
                        WHERE name IN ('users','customers','orders')
                        """);
                stmt.executeUpdate("""
                        INSERT INTO schema_versions(version,note,applied_at,recorded_at)
                        VALUES (1,'Fixture version','2026-12-09T08:00:00Z','2026-12-09T08:00:00Z')
                        """);
                stmt.execute("CREATE INDEX fixture_customer_name ON customers(name)");
                stmt.execute("""
                        CREATE TRIGGER fixture_order_update AFTER UPDATE OF order_number ON orders
                        BEGIN INSERT INTO app_settings VALUES ('fixture.order',NEW.order_number); END
                        """);
            }
        });
        return legacy;
    }

    private static String legacySchema() {
        return SchemaInitializer.loadSchemaSql()
                .replace(",\n    FOREIGN KEY (assigned_station_id) REFERENCES warehouse_locations(id) ON DELETE SET NULL", "")
                .replace(",\n    FOREIGN KEY (assigned_forklift_id) REFERENCES users(id) ON DELETE SET NULL", "")
                .replace(",\n    FOREIGN KEY (dispatch_location_id) REFERENCES warehouse_locations(id) ON DELETE SET NULL", "")
                .replace(" CHECK (partner_type IN ('CUSTOMER', 'SUPPLIER', 'BOTH'))", "");
    }

    private static void createDatabase(DatabaseManager db, String schema) {
        db.runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                for (String sql : SqlScript.statements(schema)) stmt.execute(sql);
            }
        });
    }

    private static void assertConstraints(Connection conn) throws SQLException {
        try (var stmt = conn.createStatement()) {
            assertEquals(1, scalar(stmt, """
                    SELECT COUNT(*) FROM pragma_foreign_key_list('users')
                    WHERE "from"='assigned_station_id' AND "table"='warehouse_locations' AND on_delete='SET NULL'
                    """));
            assertEquals(2, scalar(stmt, """
                    SELECT COUNT(*) FROM pragma_foreign_key_list('orders') WHERE on_delete='SET NULL'
                    AND (("from"='assigned_forklift_id' AND "table"='users')
                         OR ("from"='dispatch_location_id' AND "table"='warehouse_locations'))
                    """));
            assertEquals(1, scalar(stmt, """
                    SELECT COUNT(*) FROM sqlite_schema WHERE name='customers' AND sql LIKE '%CHECK (partner_type IN%'
                    """));
        }
    }

    private static List<Integer> tablePages(DatabaseManager db) throws SQLException {
        try (var conn = db.getConnection(); var stmt = conn.createStatement(); var rows = stmt.executeQuery("""
                SELECT rootpage FROM sqlite_schema WHERE name IN ('users','orders','customers') ORDER BY name
                """)) {
            var pages = new java.util.ArrayList<Integer>();
            while (rows.next()) pages.add(rows.getInt(1));
            return pages;
        }
    }

    private static int scalar(Statement stmt, String sql) throws SQLException {
        try (var row = stmt.executeQuery(sql)) {
            assertTrue(row.next());
            return row.getInt(1);
        }
    }

    private static void execute(DatabaseManager db, String sql) throws SQLException {
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            stmt.executeUpdate(sql);
        }
    }
}
