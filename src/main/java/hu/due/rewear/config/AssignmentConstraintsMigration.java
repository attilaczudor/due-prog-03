package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Brings the assignment columns and partner types added by older releases up to the bundled schema. */
public final class AssignmentConstraintsMigration {
    private static final String PARTNER_TYPES = "('CUSTOMER', 'SUPPLIER', 'BOTH')";
    private static final Pattern PARTNER_TYPE_CHECK = Pattern.compile(
            "(?i:CHECK)\\s*\\(\\s*partner_type\\s+(?i:IN)\\s*\\(\\s*'CUSTOMER'\\s*,\\s*'SUPPLIER'\\s*,\\s*'BOTH'\\s*\\)\\s*\\)");
    private static final List<Assignment> ASSIGNMENTS = List.of(
            new Assignment("users", "assigned_station_id", "warehouse_locations"),
            new Assignment("orders", "assigned_forklift_id", "users"),
            new Assignment("orders", "dispatch_location_id", "warehouse_locations"));

    private record Assignment(String table, String column, String target) { }

    private record Layout(Set<String> rebuildTables, boolean canonical) { }

    private final DatabaseManager db;

    AssignmentConstraintsMigration(DatabaseManager db) {
        this.db = db;
    }

    /** Checks a restore candidate through its read-only connection before the live workspace is touched. */
    public static void validateBackup(Connection conn) throws SQLException {
        if (validateLegacy(conn, SchemaInitializer.loadSchemaSql())) {
            validateStoredValues(conn);
        }
    }

    /** Validates an older layout before startup can write to it. Returns whether the constraints were already present. */
    static boolean validateLegacy(Connection conn, String schema) throws SQLException {
        Layout layout = inspectLayout(conn);
        if (layout.canonical()) return true;
        validateStoredValues(conn);
        if (!layout.rebuildTables().isEmpty()) {
            // Ask SQLite for the proposed columns using the same definitions the rebuild will use.
            try (var definitions = DriverManager.getConnection("jdbc:sqlite::memory:"); var stmt = definitions.createStatement()) {
                for (String table : layout.rebuildTables()) {
                    stmt.execute("CREATE TABLE " + table + " (" + SortingRosterMigration.tableDefinition(schema, table));
                    SortingRosterMigration.requireRetainedColumns(table, SortingRosterMigration.columns(conn, table),
                            SortingRosterMigration.columns(definitions, table), Set.of());
                }
            }
        }
        return false;
    }

    void upgrade(String schema) {
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            if (inspectLayout(conn).canonical()) return;

            // Parent rows keep their ids. Disable cascades while replacing their tables, then check the new keys.
            stmt.execute("PRAGMA foreign_keys = OFF");
            DatabaseManager.beginTransaction(conn, true);
            try {
                validateStoredValues(conn);
                for (String table : inspectLayout(conn).rebuildTables()) {
                    var objects = schemaObjects(conn, table);
                    SortingRosterMigration.rebuild(conn, schema, table);
                    for (String sql : objects) {
                        stmt.execute(sql);
                    }
                    SortingRosterMigration.recreateIndexes(conn, schema, table);
                    try (var problem = stmt.executeQuery("PRAGMA foreign_key_check(" + table + ")")) {
                        if (problem.next()) {
                            throw new SQLException("Invalid reference in " + table + " row " + problem.getLong(2)
                                    + " to " + problem.getString(3));
                        }
                    }
                }
                if (!inspectLayout(conn).canonical()) {
                    throw new SQLException("Assignment or partner-type constraints are still missing after the upgrade.");
                }
                conn.commit();
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new DaoException("Could not upgrade the warehouse assignments and partner types: " + ex.getMessage(), ex);
        }
    }

    private static Layout inspectLayout(Connection conn) throws SQLException {
        var rebuild = new LinkedHashSet<String>();
        boolean allColumnsPresent = true;
        for (Assignment assignment : ASSIGNMENTS) {
            if (!hasColumn(conn, assignment.table(), assignment.column())) {
                allColumnsPresent = false;
            } else if (!hasExpectedForeignKey(conn, assignment)) {
                rebuild.add(assignment.table());
            }
        }
        if (!hasColumn(conn, "customers", "partner_type")) {
            allColumnsPresent = false;
        } else if (!hasPartnerTypeCheck(conn)) {
            rebuild.add("customers");
        }
        return new Layout(rebuild, allColumnsPresent && rebuild.isEmpty());
    }

    private static boolean hasColumn(Connection conn, String table, String column) throws SQLException {
        try (var find = conn.prepareStatement("SELECT 1 FROM pragma_table_info(?) WHERE name=? COLLATE NOCASE")) {
            find.setString(1, table);
            find.setString(2, column);
            try (var row = find.executeQuery()) {
                return row.next();
            }
        }
    }

    private static boolean hasExpectedForeignKey(Connection conn, Assignment assignment) throws SQLException {
        try (var find = conn.prepareStatement("""
                SELECT "table", "to", on_delete FROM pragma_foreign_key_list(?) WHERE "from"=? COLLATE NOCASE
                """)) {
            find.setString(1, assignment.table());
            find.setString(2, assignment.column());
            try (var rows = find.executeQuery()) {
                return rows.next()
                        && assignment.target().equalsIgnoreCase(rows.getString(1))
                        && "id".equalsIgnoreCase(rows.getString(2))
                        && "SET NULL".equalsIgnoreCase(rows.getString(3))
                        && !rows.next();
            }
        }
    }

    private static boolean hasPartnerTypeCheck(Connection conn) throws SQLException {
        try (var stmt = conn.createStatement();
             var row = stmt.executeQuery("SELECT sql FROM sqlite_schema WHERE name='customers' AND type='table'")) {
            return row.next() && PARTNER_TYPE_CHECK.matcher(row.getString(1)).find();
        }
    }

    private static void validateStoredValues(Connection conn) throws SQLException {
        for (Assignment assignment : ASSIGNMENTS) {
            if (!hasColumn(conn, assignment.table(), assignment.column())) continue;
            String sql = """
                    SELECT source.id, source.%2$s FROM %1$s source
                    WHERE source.%2$s IS NOT NULL AND NOT EXISTS (
                        SELECT 1 FROM %3$s target WHERE target.id = source.%2$s
                    ) ORDER BY source.id LIMIT 1
                    """.formatted(assignment.table(), assignment.column(), assignment.target());
            try (var stmt = conn.createStatement(); var row = stmt.executeQuery(sql)) {
                if (row.next()) {
                    throw new SQLException("%s row %d has %s=%s, which does not exist in %s."
                            .formatted(assignment.table(), row.getLong(1), assignment.column(), row.getString(2),
                                    assignment.target()));
                }
            }
        }
        if (hasColumn(conn, "customers", "partner_type")) {
            try (var stmt = conn.createStatement(); var row = stmt.executeQuery(
                    "SELECT id, partner_type FROM customers WHERE partner_type IS NULL OR partner_type NOT IN "
                            + PARTNER_TYPES + " ORDER BY id LIMIT 1")) {
                if (row.next()) {
                    throw new SQLException("Customer row %d has unsupported partner_type=%s."
                            .formatted(row.getLong(1), row.getString(2)));
                }
            }
        }
    }

    private static List<String> schemaObjects(Connection conn, String table) throws SQLException {
        try (var find = conn.prepareStatement("""
                SELECT sql FROM sqlite_schema
                WHERE tbl_name=? AND type IN ('index', 'trigger') AND sql IS NOT NULL
                ORDER BY type, name
                """)) {
            find.setString(1, table);
            try (var rows = find.executeQuery()) {
                var statements = new ArrayList<String>();
                while (rows.next()) statements.add(rows.getString(1));
                return statements;
            }
        }
    }
}
