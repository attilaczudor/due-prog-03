package hu.due.rewear.config;

import hu.due.rewear.dao.DaoDateUtil;
import hu.due.rewear.dao.DaoException;
import hu.due.rewear.util.BusinessClock;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class SortingRosterMigration {
    private final DatabaseManager db;

    SortingRosterMigration(DatabaseManager db) {
        this.db = db;
    }

    void upgrade(String schema) {
        try (var conn = db.getConnection(); var statement = conn.createStatement()) {
            if (!columns(conn, "sorting_teams").containsKey("helper_id")) return;
            // SQLite's table rebuild procedure defers foreign key validation until the replacement tables are in place.
            statement.execute("PRAGMA foreign_keys = OFF");
            conn.setAutoCommit(false);
            try {
                statement.executeUpdate("""
                        INSERT OR IGNORE INTO sorting_team_helpers(team_id,helper_id)
                        SELECT id,helper_id FROM sorting_teams
                        """);
                statement.executeUpdate("""
                        INSERT OR IGNORE INTO sorting_request_helpers(request_id,helper_id)
                        SELECT id,helper_id FROM sorting_requests
                        """);
                backfillPackers(conn);
                rebuild(conn, schema, "sorting_teams", Set.of("helper_id"));
                rebuild(conn, schema, "sorting_requests", Set.of("helper_id"));
                statement.execute("CREATE INDEX IF NOT EXISTS idx_sorting_requests_sorter_day ON sorting_requests(sorter_id,work_day)");
                try (var problem = statement.executeQuery("PRAGMA foreign_key_check")) {
                    if (problem.next()) throw new SQLException("Invalid foreign key after sorting roster update: " + problem.getString(1));
                }
                conn.commit();
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new DaoException("Could not upgrade sorting team assignments", ex);
        }
    }

    private static void backfillPackers(Connection conn) throws SQLException {
        try (var find = conn.prepareStatement("""
                SELECT b.id,b.packed_at,r.helper_id FROM sorting_bags b
                JOIN sorting_requests r ON r.id=b.request_id WHERE b.packed_at IS NOT NULL AND b.packed_by IS NULL
                """); var rows = find.executeQuery();
             var update = conn.prepareStatement("UPDATE sorting_bags SET packed_by=?, pack_day=? WHERE id=?")) {
            while (rows.next()) {
                update.setLong(1, rows.getLong("helper_id"));
                String packDay = null;
                try {
                    packDay = DaoDateUtil.parseForMigration(rows.getString("packed_at"))
                            .atZone(BusinessClock.ZONE).toLocalDate().toString();
                } catch (DateTimeException ex) {
                    // TimestampMigration will report this value. The helper assignment is still known.
                }
                update.setString(2, packDay);
                update.setLong(3, rows.getLong("id"));
                update.addBatch();
            }
            update.executeBatch();
        }
    }

    static void rebuild(Connection conn, String schema, String table) throws SQLException {
        rebuild(conn, schema, table, Set.of());
    }

    private static void rebuild(Connection conn, String schema, String table, Set<String> retiredColumns)
            throws SQLException {
        if (conn.getAutoCommit()) {
            throw new SQLException("Rebuilding " + table + " requires a transaction.");
        }
        String prefix = "CREATE TABLE IF NOT EXISTS " + table + " (";
        String canonical = SqlScript.statements(schema).stream()
                .map(statement -> statement.indexOf(prefix) < 0 ? "" : statement.substring(statement.indexOf(prefix)))
                .filter(statement -> !statement.isEmpty()).findFirst()
                .orElseThrow(() -> new IllegalStateException("Missing definition of " + table));
        String replacement = table + "_new";
        var existing = columns(conn, table);
        try (var statement = conn.createStatement()) {
            statement.execute("CREATE TABLE " + replacement + " (" + canonical.substring(prefix.length()));
            var next = columns(conn, replacement);
            var omitted = existing.entrySet().stream()
                    .filter(column -> !next.containsKey(column.getKey()) || column.getValue() && !next.get(column.getKey()))
                    .map(Map.Entry::getKey)
                    .filter(column -> !retiredColumns.contains(column))
                    .toList();
            if (!omitted.isEmpty()) {
                throw new SQLException("Rebuilding " + table + " would discard columns: " + String.join(", ", omitted));
            }
            var shared = next.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey)
                    .filter(existing::containsKey)
                    .map(column -> '"' + column.replace("\"", "\"\"") + '"')
                    .toList();
            String columns = String.join(",", shared);
            statement.executeUpdate("INSERT INTO " + replacement + " (" + columns + ") SELECT " + columns + " FROM " + table);
            statement.execute("DROP TABLE " + table);
            statement.execute("ALTER TABLE " + replacement + " RENAME TO " + table);
        }
    }

    static void recreateIndexes(Connection conn, String schema, String table) throws SQLException {
        String tableClause = " on " + table.toLowerCase(Locale.ROOT) + "(";
        try (var statement = conn.createStatement()) {
            for (String sql : SqlScript.statements(schema)) {
                String lower = sql.toLowerCase(Locale.ROOT);
                if ((lower.startsWith("create index") || lower.startsWith("create unique index"))
                        && lower.contains(tableClause)) {
                    statement.execute(sql);
                }
            }
        }
    }

    /** Includes generated columns in the loss check while restricting the copy to writable columns. */
    private static Map<String, Boolean> columns(Connection conn, String table) throws SQLException {
        try (var statement = conn.prepareStatement("SELECT name, hidden FROM pragma_table_xinfo(?)")) {
            statement.setString(1, table);
            try (var rows = statement.executeQuery()) {
                var writable = new LinkedHashMap<String, Boolean>();
                while (rows.next()) {
                    writable.put(rows.getString("name").toLowerCase(Locale.ROOT), rows.getInt("hidden") == 0);
                }
                return writable;
            }
        }
    }
}
