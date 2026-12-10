package hu.due.rewear.config;

import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.PackageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Existing package weights become whole kilograms (maintainer decision, 10 December 2026), and what is
 * worked out from a package's weight follows it: an order's total weight, an open stocktake's expected and
 * counted grams. Issued paperwork and closed stocktakes are history and stay as they were.
 */
class WholeKilogramMigrationTest {

    @TempDir
    Path tempDir;

    private AppContext open(String name) {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        return new AppContext(new DatabaseManager(tempDir.resolve(name + ".db")),
                new AppPreferences(tempDir.resolve(name + ".properties")), i18n);
    }

    @Test
    void existingWeightsAreRoundedHalfUpAndWhatDependsOnThemFollows() throws Exception {
        AppContext ctx = open("legacy");
        DatabaseManager db = ctx.getDatabaseManager();

        long onOrder;
        long orderId;
        long tiny;
        long formatOnly;
        long counted;
        long openSession;
        long closedSession;
        try (Connection conn = db.getConnection(); Statement stmt = conn.createStatement()) {
            onOrder = scalar(stmt, "SELECT package_id FROM order_items ORDER BY id LIMIT 1");
            orderId = scalar(stmt, "SELECT order_id FROM order_items WHERE package_id = " + onOrder);
            tiny = scalar(stmt, "SELECT id FROM inventory_packages WHERE status = 'IN_STOCK' ORDER BY id LIMIT 1");
            formatOnly = scalar(stmt, "SELECT id FROM inventory_packages WHERE status = 'IN_STOCK' AND id > " + tiny + " ORDER BY id LIMIT 1");
            counted = scalar(stmt, "SELECT id FROM inventory_packages WHERE status = 'IN_STOCK' AND id > " + formatOnly + " ORDER BY id LIMIT 1");
            long user = scalar(stmt, "SELECT id FROM users ORDER BY id LIMIT 1");

            // Weights as an older version could leave them: to the gram, below a kilogram, "30.0".
            stmt.execute("UPDATE inventory_packages SET weight_kg = '22.5' WHERE id = " + onOrder);
            stmt.execute("UPDATE inventory_packages SET weight_kg = '0.3' WHERE id = " + tiny);
            stmt.execute("UPDATE inventory_packages SET weight_kg = '30.0' WHERE id = " + formatOnly);
            stmt.execute("UPDATE inventory_packages SET weight_kg = '12.49' WHERE id = " + counted);
            stmt.execute("UPDATE orders SET total_weight_kg = '999' WHERE id = " + orderId);
            stmt.execute("INSERT INTO stocktake_sessions (status, started_by, started_at) VALUES ('OPEN', "
                    + user + ", '2026-12-01T08:00:00Z')");
            openSession = scalar(stmt, "SELECT MAX(id) FROM stocktake_sessions");
            stmt.execute("INSERT INTO stocktake_sessions (status, started_by, started_at, closed_by, closed_at) VALUES "
                    + "('CLOSED', " + user + ", '2026-11-01T08:00:00Z', " + user + ", '2026-11-01T09:00:00Z')");
            closedSession = scalar(stmt, "SELECT MAX(id) FROM stocktake_sessions");
            for (long session : List.of(openSession, closedSession)) {
                stmt.execute("INSERT INTO stocktake_counts (session_id, package_id, outcome, expected_grams, counted_grams, "
                        + "counted_by, counted_at) VALUES (" + session + ", " + counted + ", 'REWEIGHED', 12490, 12620, "
                        + user + ", '2026-11-01T08:30:00Z')");
            }
        }

        int rewritten = new WholeKilogramMigration(db).upgrade();

        try (Connection conn = db.getConnection(); Statement stmt = conn.createStatement()) {
            assertEquals("23", weight(stmt, onOrder), "22.5 kg rounds half up");
            assertEquals("1", weight(stmt, tiny), "A package is at least one kilogram");
            assertEquals("30", weight(stmt, formatOnly), "A whole weight is rewritten without its decimal point");
            assertEquals("12", weight(stmt, counted));
            assertTrue(rewritten >= 4, "Rewritten: " + rewritten);

            BigDecimal sum = BigDecimal.ZERO;
            try (ResultSet rs = stmt.executeQuery("SELECT ip.weight_kg FROM order_items oi JOIN inventory_packages ip "
                    + "ON ip.id = oi.package_id WHERE oi.order_id = " + orderId)) {
                while (rs.next()) {
                    sum = sum.add(new BigDecimal(rs.getString(1)));
                }
            }
            assertEquals(0, sum.compareTo(new BigDecimal(text(stmt,
                    "SELECT total_weight_kg FROM orders WHERE id = " + orderId))),
                    "The order's total weight is the sum of its rounded packages");

            assertEquals(12000, scalar(stmt, "SELECT expected_grams FROM stocktake_counts WHERE session_id = " + openSession));
            assertEquals(13000, scalar(stmt, "SELECT counted_grams FROM stocktake_counts WHERE session_id = " + openSession),
                    "A count still to be applied is rounded the way the package is");
            assertEquals(12490, scalar(stmt, "SELECT expected_grams FROM stocktake_counts WHERE session_id = " + closedSession),
                    "A closed stocktake is history");
            assertEquals(12620, scalar(stmt, "SELECT counted_grams FROM stocktake_counts WHERE session_id = " + closedSession));

            assertEquals(0, scalar(stmt, "SELECT COUNT(*) FROM inventory_packages WHERE weight_kg GLOB '*[^0-9]*'"),
                    "Every stored weight is whole kilograms");
        }
        assertEquals(0, new WholeKilogramMigration(db).upgrade(), "A second run changes nothing");
    }

    @Test
    void anUpgradedWorkspaceGetsTheStarterCommonWeightsOnceAndAFreshOneHasThem() throws Exception {
        AppContext fresh = open("fresh");
        Map<String, List<Integer>> freshWeights = commonWeights(fresh);
        assertEquals(List.of(45, 55), freshWeights.get("A"));
        assertEquals(List.of(15, 20, 25), freshWeights.get("B"));
        assertEquals(List.of(), freshWeights.get("C"));

        // An installation from before the column: drop it, rename one starter type, and start again.
        try (Connection conn = fresh.getDatabaseManager().getConnection(); Statement stmt = conn.createStatement()) {
            // The change-log triggers name every column; startup installs them again.
            List<String> triggers = new java.util.ArrayList<>();
            try (ResultSet rs = stmt.executeQuery("SELECT name FROM sqlite_schema WHERE type = 'trigger' AND tbl_name = 'package_types'")) {
                while (rs.next()) {
                    triggers.add(rs.getString(1));
                }
            }
            for (String trigger : triggers) {
                stmt.execute("DROP TRIGGER \"" + trigger + "\"");
            }
            stmt.execute("ALTER TABLE package_types DROP COLUMN common_weights_kg");
            stmt.execute("UPDATE package_types SET name_en = 'Our big bale' WHERE code = 'A'");
        }
        AppContext upgraded = open("fresh");
        Map<String, List<Integer>> upgradedWeights = commonWeights(upgraded);
        assertEquals(List.of(), upgradedWeights.get("A"), "A type somebody renamed is theirs and is left empty");
        assertEquals(List.of(15, 20, 25), upgradedWeights.get("B"));
        try (Connection conn = upgraded.getDatabaseManager().getConnection()) {
            assertEquals(SchemaVersion.CURRENT, SchemaVersion.current(conn).orElseThrow());
        }

        // Cleared by the user: the next start does not bring it back.
        PackageType bag = upgraded.getDictionaryDao().findPackageTypes(false).stream()
                .filter(p -> p.code().equals("B")).findFirst().orElseThrow();
        upgraded.getDictionaryDao().updatePackageType(bag.id(), bag.code(), bag.nameEn(), bag.nameHu(),
                bag.tareWeightKg(), bag.maxWeightKg(), List.of(), bag.active());
        assertEquals(List.of(), commonWeights(open("fresh")).get("B"));
    }

    private static Map<String, List<Integer>> commonWeights(AppContext ctx) {
        return ctx.getDictionaryDao().findPackageTypes(false).stream()
                .collect(Collectors.toMap(PackageType::code, PackageType::commonWeightsKg));
    }

    private static String weight(Statement stmt, long packageId) throws SQLException {
        return text(stmt, "SELECT weight_kg FROM inventory_packages WHERE id = " + packageId);
    }

    private static String text(Statement stmt, String sql) throws SQLException {
        try (ResultSet rs = stmt.executeQuery(sql)) {
            assertTrue(rs.next(), sql);
            return rs.getString(1);
        }
    }

    private static long scalar(Statement stmt, String sql) throws SQLException {
        try (ResultSet rs = stmt.executeQuery(sql)) {
            assertTrue(rs.next(), sql);
            return rs.getLong(1);
        }
    }
}
