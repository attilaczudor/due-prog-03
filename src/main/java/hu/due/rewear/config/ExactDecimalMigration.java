package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Moves money, mass and exchange rates from SQLite's {@code REAL} to an exact decimal string.
 * <p>
 * A binary floating point number cannot hold every decimal amount, so an amount written as {@code REAL} is
 * not always the amount that comes back, and adding many of them drifts. Each money column is rewritten as
 * text. SQLite already renders a stored float as a short decimal, so the conversion itself is clean; the
 * {@code printf} step is there to cap an amount that carries more precision than money ever should — a price
 * left behind by a division, say — at four decimals, which is more than any currency used here needs. An
 * exchange rate keeps six, because a currency quoted per hundred units has more places once divided down.
 * <p>
 * Column types in SQLite belong to the table definition, so each table is rebuilt once from the current
 * schema, its indexes recreated and its ids preserved.
 */
final class ExactDecimalMigration {

    /**
     * Every column that must be exact, by table: money, mass in kilograms, and the exchange rate the forint
     * amounts are computed from. Percentages are left alone — the values in use are exact in binary.
     */
    private static final Map<String, List<String>> EXACT_COLUMNS = Map.of(
            "garment_types", List.of("price_eur_per_kg", "price_huf_per_kg"),
            "quality_grades", List.of("default_price_per_kg", "default_price_huf_per_kg"),
            "package_types", List.of("tare_weight_kg", "max_weight_kg"),
            "warehouse_locations", List.of("max_capacity_kg"),
            "inventory_packages", List.of("weight_kg"),
            "orders", List.of("total_price", "total_weight_kg"),
            "order_items", List.of("price_per_kg", "line_total"),
            "invoices", List.of("net_amount", "vat_amount", "gross_amount", "exchange_rate"),
            "invoice_items", List.of("unit_price", "line_net", "quantity"));

    private final DatabaseManager db;

    ExactDecimalMigration(DatabaseManager db) {
        this.db = db;
    }

    void upgrade(String schema) {
        try (var conn = db.getConnection(); var statement = conn.createStatement()) {
            List<String> stale = EXACT_COLUMNS.keySet().stream().sorted()
                    .filter(table -> !realColumns(conn, table).isEmpty()).toList();
            if (stale.isEmpty()) {
                return;
            }
            statement.execute("PRAGMA foreign_keys = OFF");
            conn.setAutoCommit(false);
            try {
                for (String table : stale) {
                    // Normalise the numbers while the column is still REAL, then rebuild the table as text.
                    for (String column : realColumns(conn, table)) {
                        String places = "exchange_rate".equals(column) ? "%.6f" : "%.4f";
                        statement.executeUpdate("UPDATE " + table + " SET " + column
                                + " = rtrim(rtrim(printf('" + places + "', " + column + "), '0'), '.')");
                    }
                    SortingRosterMigration.rebuild(conn, schema, table);
                    SortingRosterMigration.recreateIndexes(conn, schema, table);
                }
                try (ResultSet problem = statement.executeQuery("PRAGMA foreign_key_check")) {
                    if (problem.next()) {
                        throw new SQLException("Invalid foreign key after the exact-decimal update: "
                                + problem.getString(1) + " row " + problem.getString(2)
                                + " -> " + problem.getString(3));
                    }
                }
                conn.commit();
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new DaoException("Could not store money, mass and rates as exact decimals", ex);
        }
    }

    /** The table's exact columns that its own definition still declares as {@code REAL}. */
    private static List<String> realColumns(Connection conn, String table) {
        try (var ps = conn.prepareStatement("PRAGMA table_info(" + table + ")");
             ResultSet rs = ps.executeQuery()) {
            List<String> exact = EXACT_COLUMNS.get(table);
            List<String> real = new ArrayList<>();
            while (rs.next()) {
                if (exact.contains(rs.getString("name")) && "REAL".equalsIgnoreCase(rs.getString("type"))) {
                    real.add(rs.getString("name"));
                }
            }
            return real;
        } catch (SQLException ex) {
            throw new DaoException("Could not inspect " + table, ex);
        }
    }

}
