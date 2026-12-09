package hu.due.rewear.config;

import hu.due.rewear.dao.DaoDateUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.List;

/**
 * Brings every moment already in the database into the one format moments are written in.
 *
 * <p>Two conventions were in use: the sorting module wrote UTC instants and everything else wrote local
 * date-times. A local date-time is not a moment — it is a moment plus a time zone somebody has to remember —
 * and the hour that repeats every autumn means two different moments can be written the same way. Ordering
 * records by one is therefore guesswork for one hour a year, which is one hour more than a handheld syncing
 * from a dead spot can afford.
 *
 * <p>Which columns hold moments is read from the database rather than listed here, by the naming rule the
 * convention states: a column whose name ends in {@code _at} holds a moment. A list written out by hand
 * would be one more thing to forget the next time a table is added.
 *
 * <p>The conversion is done in Java, one row at a time, because SQLite has no time zone database: it can add
 * a fixed offset but it does not know that Budapest was an hour ahead of UTC in November and two in July.
 * A database records completion only after a clean pass. Values without a unique interpretation
 * stay available for repair, and other values can still be converted.
 */
final class TimestampMigration {

    private static final Logger LOG = LoggerFactory.getLogger(TimestampMigration.class);
    private static final String COMPLETE = "schema.timestamps.utc.v1";
    private static final int NOTICE_LIMIT = 12;

    private final DatabaseManager db;

    TimestampMigration(DatabaseManager db) {
        this.db = db;
    }

    /** One column that holds moments. */
    private record MomentColumn(String table, String column) { }

    private record Conversion(long rowId, String canonical) { }

    TimestampUpgradeReport upgrade() {
        var result = db.executeInImmediateTransaction(conn -> {
            if (completed(conn)) {
                return new TimestampUpgradeReport(0, 0, List.of(), true);
            }

            var sample = new ArrayList<TimestampUpgradeReport.Cell>();
            int converted = 0;
            int invalid = 0;
            for (MomentColumn column : momentColumns(conn)) {
                ColumnResult outcome = convert(conn, column, sample);
                converted += outcome.converted();
                invalid += outcome.invalid();
            }
            if (invalid == 0) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO app_settings(setting_key, setting_value) VALUES (?, '1')
                        """)) {
                    ps.setString(1, COMPLETE);
                    ps.executeUpdate();
                }
            }
            return new TimestampUpgradeReport(converted, invalid, sample, false);
        });
        if (result.converted() > 0) {
            LOG.info("Rewrote {} stored moments into UTC instants", result.converted());
        }
        if (result.needsReview()) {
            LOG.warn("Kept {} uncertain timestamp values for review. Sample locations: {}",
                    result.invalidCount(), result.locations());
        }
        return result;
    }

    private static boolean completed(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM app_settings WHERE setting_key = ?")) {
            ps.setString(1, COMPLETE);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Every {@code _at} column of every ordinary table, as the database itself reports them. */
    private static List<MomentColumn> momentColumns(Connection conn) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("""
                     SELECT name FROM sqlite_master WHERE type = 'table'
                       AND name NOT LIKE 'sqlite_%' ORDER BY name""")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        List<MomentColumn> columns = new ArrayList<>();
        for (String table : tables) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + quote(table) + ")")) {
                while (rs.next()) {
                    String column = rs.getString("name");
                    if (column.endsWith("_at")) {
                        columns.add(new MomentColumn(table, column));
                    }
                }
            }
        }
        return columns;
    }

    private record ColumnResult(int converted, int invalid) { }

    private static ColumnResult convert(Connection conn, MomentColumn column,
                                        List<TimestampUpgradeReport.Cell> sample) throws SQLException {
        String table = quote(column.table());
        String field = quote(column.column());
        var conversions = new ArrayList<Conversion>();
        int invalid = 0;
        // The tables use several primary key shapes, so use SQLite's rowid in the repair report.
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT rowid, " + field + " FROM " + table
                     + " WHERE " + field + " IS NOT NULL AND " + field + " <> '' ORDER BY rowid")) {
            while (rs.next()) {
                long rowId = rs.getLong(1);
                String raw = rs.getString(2);
                try {
                    String canonical = DaoDateUtil.format(DaoDateUtil.parseForMigration(raw));
                    if (!DaoDateUtil.isCanonicalMoment(canonical)) {
                        throw new DateTimeException("Timestamp is outside the stored year range");
                    }
                    if (!raw.equals(canonical)) {
                        conversions.add(new Conversion(rowId, canonical));
                    }
                } catch (DateTimeException ex) {
                    invalid++;
                    if (sample.size() < NOTICE_LIMIT) {
                        sample.add(new TimestampUpgradeReport.Cell(column.table(), column.column(), rowId));
                    }
                }
            }
        }
        if (!conversions.isEmpty()) {
            try (PreparedStatement update = conn.prepareStatement(
                    "UPDATE " + table + " SET " + field + " = ? WHERE rowid = ?")) {
                for (Conversion conversion : conversions) {
                    update.setString(1, conversion.canonical());
                    update.setLong(2, conversion.rowId());
                    update.addBatch();
                }
                update.executeBatch();
            }
        }
        return new ColumnResult(conversions.size(), invalid);
    }

    /** SQLite identifier quoting, for the one table whose name could ever need it. */
    private static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }
}
