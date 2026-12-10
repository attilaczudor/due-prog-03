package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Upgrades older SQLite workspaces so they enforce the same flag, event-type, and exact-decimal
 * {@code CHECK} constraints that fresh databases receive from {@code schema.sql} (audit finding C10).
 */
final class SchemaConstraintsMigration {

    private static final Map<String, List<String>> REQUIRED_CHECKS = new LinkedHashMap<>();

    static {
        REQUIRED_CHECKS.put("role_module_permissions", List.of("enabled in (0, 1)"));
        REQUIRED_CHECKS.put("invoice_events", List.of("event_type in (", "from_status is null or from_status in (", "to_status is null or to_status in ("));
        REQUIRED_CHECKS.put("purchase_lot_events", List.of("event_type in ("));
        REQUIRED_CHECKS.put("nav_report_events", List.of("from_state is null or from_state in (", "to_state in ("));
        for (String decimalTable : List.of(
                "garment_types", "quality_grades", "package_types", "warehouse_locations",
                "inventory_packages", "orders", "order_items", "bank_accounts",
                "bank_transactions", "invoices", "invoice_items", "purchase_lots")) {
            REQUIRED_CHECKS.put(decimalTable, List.of("not glob '*[^0-9.]*'"));
        }
    }

    private final DatabaseManager db;

    SchemaConstraintsMigration(DatabaseManager db) {
        this.db = db;
    }

    /** True when every constrained table already carries its canonical CHECK constraints in {@code sqlite_schema}. */
    static boolean isCanonical(Connection conn) throws SQLException {
        return staleTables(conn).isEmpty();
    }

    void upgrade(String schema) {
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            List<String> stale = staleTables(conn);
            if (stale.isEmpty()) {
                return;
            }
            stmt.execute("PRAGMA foreign_keys = OFF");
            DatabaseManager.beginTransaction(conn, true);
            try {
                for (String table : stale) {
                    List<String> triggers = nonChangelogTriggers(conn, table);
                    SortingRosterMigration.rebuild(conn, schema, table);
                    SortingRosterMigration.recreateIndexes(conn, schema, table);
                    for (String triggerSql : triggers) {
                        stmt.execute(triggerSql);
                    }
                }
                try (var problem = stmt.executeQuery("PRAGMA foreign_key_check")) {
                    if (problem.next()) {
                        throw new SQLException("Invalid foreign key after constraint upgrade in "
                                + problem.getString(1) + " row " + problem.getString(2)
                                + " -> " + problem.getString(3));
                    }
                }
                if (!staleTables(conn).isEmpty()) {
                    throw new SQLException("Schema CHECK constraints are still missing after upgrade: " + staleTables(conn));
                }
                conn.commit();
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new DaoException("Could not upgrade schema CHECK constraints: " + ex.getMessage(), ex);
        }
    }

    private static List<String> staleTables(Connection conn) throws SQLException {
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : REQUIRED_CHECKS.entrySet()) {
            String ddl = tableSql(conn, entry.getKey());
            if (ddl == null) {
                continue;
            }
            String lower = ddl.toLowerCase(Locale.ROOT);
            for (String marker : entry.getValue()) {
                if (!lower.contains(marker)) {
                    stale.add(entry.getKey());
                    break;
                }
            }
        }
        return stale;
    }

    private static String tableSql(Connection conn, String table) throws SQLException {
        try (var ps = conn.prepareStatement("SELECT sql FROM sqlite_schema WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static List<String> nonChangelogTriggers(Connection conn, String table) throws SQLException {
        List<String> triggers = new ArrayList<>();
        try (var ps = conn.prepareStatement("""
                SELECT name, sql FROM sqlite_schema
                WHERE type = 'trigger' AND tbl_name = ? AND sql IS NOT NULL
                ORDER BY name
                """)) {
            ps.setString(1, table);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (!name.startsWith("cl_")) {
                        triggers.add(rs.getString(2));
                    }
                }
            }
        }
        return triggers;
    }
}
