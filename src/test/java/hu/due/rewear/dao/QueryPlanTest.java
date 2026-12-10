package hu.due.rewear.dao;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic {@code EXPLAIN QUERY PLAN} verification for badge refreshes, package filters/allocation,
 * stocktake missing queries, and the NAV reporting queue. Confirms declared indexes are actually used
 * rather than falling back to full-table scans when a new query or dropped index slips in.
 */
class QueryPlanTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;

    @BeforeEach
    void openWorkspace() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(
                new DatabaseManager(tempDir.resolve("query-plan.db")),
                new AppPreferences(tempDir.resolve("query-plan.properties")),
                i18n);
    }

    private List<String> explain(String sql) throws SQLException {
        List<String> lines = new ArrayList<>();
        try (Connection conn = ctx.getDatabaseManager().getConnection();
             PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                lines.add(rs.getString(4));
            }
        }
        return lines;
    }

    private void assertUsesIndex(String sql, String scannedTableToForbid, String... expectedIndexes)
            throws SQLException {
        List<String> plan = explain(sql);
        String joined = String.join("\n", plan);
        assertTrue(plan.stream().anyMatch(line -> java.util.Arrays.stream(expectedIndexes).anyMatch(expectedIndex ->
                        line.contains("USING INDEX " + expectedIndex)
                                || line.contains("USING COVERING INDEX " + expectedIndex))),
                "Expected query plan to use one of " + java.util.Arrays.toString(expectedIndexes)
                        + ", got:\n" + joined + "\nSQL: " + sql);
        if (scannedTableToForbid != null) {
            assertFalse(plan.stream().anyMatch(line ->
                            line.startsWith("SCAN " + scannedTableToForbid + " ")
                                    || line.equals("SCAN " + scannedTableToForbid)),
                    "Query must not full-scan " + scannedTableToForbid + ", got:\n" + joined + "\nSQL: " + sql);
        }
    }

    @Test
    void badgeQueriesUseDeclaredIndexes() throws SQLException {
        assertUsesIndex("SELECT COUNT(*) FROM invoices WHERE status = 'OVERDUE'",
                "invoices", "idx_invoices_status");
        assertUsesIndex("SELECT i.id FROM invoices i WHERE i.status = 'OVERDUE' ORDER BY i.issue_date DESC, i.id DESC",
                "i", "idx_invoices_status");
        assertUsesIndex("SELECT COUNT(*) FROM orders WHERE status IN ('DRAFT', 'PACKING')",
                "orders", "idx_orders_status");
        assertUsesIndex("SELECT COUNT(*) FROM user_todos WHERE user_id = 1 AND completed = 0",
                "user_todos", "idx_user_todos_user");
        assertUsesIndex("SELECT COUNT(*) FROM notifications WHERE user_id = 1 AND is_read = 0",
                "notifications", "idx_notifications_user_read");
        assertUsesIndex("SELECT COUNT(*) FROM emails WHERE owner_user_id = 1 AND folder = 'INBOX' AND is_read = 0",
                "emails", "idx_emails_owner_folder");
        assertUsesIndex("""
                        SELECT COUNT(*) FROM inventory_packages ip
                        JOIN warehouse_locations wl ON wl.id = ip.location_id
                        WHERE ip.status = 'IN_STOCK' AND wl.location_type = 'OPERATOR_STATION' AND wl.active = 1
                        """,
                "ip", "idx_packages_status");
    }

    @Test
    void packageFilterLookupAndAllocationQueriesUseDeclaredIndexes() throws SQLException {
        assertUsesIndex("SELECT id FROM inventory_packages WHERE status = 'IN_STOCK'",
                "inventory_packages", "idx_packages_status");
        assertUsesIndex("SELECT id FROM inventory_packages WHERE location_id = 1",
                "inventory_packages", "idx_packages_location");
        assertUsesIndex("SELECT id FROM inventory_packages WHERE qr_code = 'PKG-1' COLLATE NOCASE",
                "inventory_packages", "idx_packages_qr_code_nocase");
        assertUsesIndex("""
                        SELECT id FROM inventory_packages
                        WHERE status = 'IN_STOCK'
                          AND target_group_id = 1
                          AND garment_type_id = 1
                          AND quality_grade_id = 1
                          AND package_type_id = 1
                        ORDER BY created_at ASC, id ASC
                        """,
                "inventory_packages", "idx_packages_order_allocation");
    }

    @Test
    void stocktakeMissingAndNavQueueQueriesUseDeclaredIndexes() throws SQLException {
        String missingSql = """
                SELECT p.id, p.qr_code, l.code, p.weight_kg FROM inventory_packages p
                JOIN warehouse_locations l ON l.id = p.location_id
                WHERE p.status IN ('IN_STOCK','RESERVED')
                  AND p.id NOT IN (SELECT package_id FROM stocktake_counts WHERE session_id = 1)
                ORDER BY l.code, p.qr_code
                """;
        assertUsesIndex(missingSql, "p", "idx_packages_status");
        assertUsesIndex(missingSql, "stocktake_counts",
                "sqlite_autoindex_stocktake_counts_1", "idx_stocktake_counts_session");

        assertUsesIndex("""
                        SELECT r.id FROM nav_invoice_reports r
                        JOIN invoices i ON i.id = r.invoice_id
                        WHERE r.state = 'PENDING' AND r.request_id IS NULL
                          AND (r.next_attempt_at IS NULL OR r.next_attempt_at <= '2026-12-10T10:00:00Z')
                        ORDER BY r.id
                        """,
                "r", "idx_nav_reports_state");
    }
}
