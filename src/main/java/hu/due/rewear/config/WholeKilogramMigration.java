package hu.due.rewear.config;

import hu.due.rewear.dao.ExactDecimal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Brings existing package weights to whole kilograms (maintainer decision, 10 December 2026).
 *
 * <p>Each package weight is rounded half up, and never below one kilogram, because a package is at least
 * that. The maintainer chose to round every package, including reserved, shipped and invoiced ones. What
 * follows from a package's weight is brought along in the same transaction:
 * <ul>
 *   <li>an order's total weight is the sum of its packages, so it is recalculated for every order holding a
 *       package that changed. Its price is not touched: line totals were fixed when each package was added,
 *       and issued invoices keep their amounts;</li>
 *   <li>an open stocktake recorded each package's expected grams when it was counted, so those follow the
 *       new weight; a counted weight is rounded the same way, because closing the stocktake writes it back as
 *       the package weight. Closed and cancelled stocktakes are history and stay as they were.</li>
 * </ul>
 *
 * <p>Idempotent: a database whose weights are already whole and written without a decimal point is left
 * alone.
 */
final class WholeKilogramMigration {

    private static final Logger LOG = LoggerFactory.getLogger(WholeKilogramMigration.class);

    private final DatabaseManager db;

    WholeKilogramMigration(DatabaseManager db) {
        this.db = db;
    }

    /** The whole-kilogram weight a stored weight becomes: half up, at least one. */
    static BigDecimal wholeKilograms(BigDecimal weightKg) {
        return weightKg.setScale(0, RoundingMode.HALF_UP).max(BigDecimal.ONE);
    }

    /** @return how many packages had their weight changed or rewritten */
    int upgrade() {
        return db.executeInTransaction(conn -> {
            Map<Long, BigDecimal> rewritten = roundPackages(conn);
            if (rewritten.isEmpty()) {
                return 0;
            }
            int orders = recalculateOrderWeights(conn, rewritten.keySet());
            int counts = followOpenStocktakes(conn, rewritten);
            LOG.info("Package weights brought to whole kilograms: {} packages, {} order totals, {} open stocktake counts",
                    rewritten.size(), orders, counts);
            return rewritten.size();
        });
    }

    private static Map<Long, BigDecimal> roundPackages(Connection conn) throws SQLException {
        Map<Long, BigDecimal> rewritten = new LinkedHashMap<>();
        try (PreparedStatement select = conn.prepareStatement("SELECT id, weight_kg FROM inventory_packages ORDER BY id");
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                String stored = rows.getString("weight_kg");
                BigDecimal whole = wholeKilograms(ExactDecimal.parse(stored));
                if (!whole.toPlainString().equals(stored)) {
                    rewritten.put(rows.getLong("id"), whole);
                }
            }
        }
        try (PreparedStatement update = conn.prepareStatement("UPDATE inventory_packages SET weight_kg = ? WHERE id = ?")) {
            for (Map.Entry<Long, BigDecimal> entry : rewritten.entrySet()) {
                update.setString(1, entry.getValue().toPlainString());
                update.setLong(2, entry.getKey());
                update.addBatch();
            }
            update.executeBatch();
        }
        return rewritten;
    }

    private static int recalculateOrderWeights(Connection conn, Set<Long> changedPackages) throws SQLException {
        List<Long> orders = new ArrayList<>();
        try (PreparedStatement select = conn.prepareStatement("SELECT DISTINCT order_id, package_id FROM order_items");
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                long orderId = rows.getLong("order_id");
                if (changedPackages.contains(rows.getLong("package_id")) && !orders.contains(orderId)) {
                    orders.add(orderId);
                }
            }
        }
        try (PreparedStatement sum = conn.prepareStatement("""
                     SELECT ip.weight_kg FROM order_items oi JOIN inventory_packages ip ON ip.id = oi.package_id
                     WHERE oi.order_id = ?
                     """);
             PreparedStatement update = conn.prepareStatement("UPDATE orders SET total_weight_kg = ? WHERE id = ?")) {
            for (long orderId : orders) {
                BigDecimal total = BigDecimal.ZERO;
                sum.setLong(1, orderId);
                try (ResultSet rows = sum.executeQuery()) {
                    while (rows.next()) {
                        total = total.add(ExactDecimal.parse(rows.getString(1)));
                    }
                }
                update.setString(1, total.toPlainString());
                update.setLong(2, orderId);
                update.executeUpdate();
            }
        }
        return orders.size();
    }

    private static int followOpenStocktakes(Connection conn, Map<Long, BigDecimal> rewritten) throws SQLException {
        int updated = 0;
        try (PreparedStatement expected = conn.prepareStatement("""
                UPDATE stocktake_counts SET expected_grams = ?
                WHERE package_id = ? AND session_id IN (SELECT id FROM stocktake_sessions WHERE status = 'OPEN')
                """)) {
            for (Map.Entry<Long, BigDecimal> entry : rewritten.entrySet()) {
                expected.setLong(1, entry.getValue().movePointRight(3).longValueExact());
                expected.setLong(2, entry.getKey());
                updated += expected.executeUpdate();
            }
        }
        // A counted weight becomes the package weight when the stocktake closes, so it is rounded the same way.
        try (PreparedStatement counted = conn.prepareStatement("""
                UPDATE stocktake_counts
                SET counted_grams = MAX(1000, ((counted_grams + 500) / 1000) * 1000)
                WHERE counted_grams IS NOT NULL AND counted_grams % 1000 <> 0
                  AND session_id IN (SELECT id FROM stocktake_sessions WHERE status = 'OPEN')
                """)) {
            updated += counted.executeUpdate();
        }
        return updated;
    }
}
