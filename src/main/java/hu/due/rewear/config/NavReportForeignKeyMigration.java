package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/** Makes the invoice foreign key retain existing NAV reports and their history. */
final class NavReportForeignKeyMigration {
    private static final String REPORTS = "nav_invoice_reports";

    private final DatabaseManager db;

    NavReportForeignKeyMigration(DatabaseManager db) {
        this.db = db;
    }

    void upgrade(String schema) {
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            if (restrictsInvoiceDeletion(conn)) return;

            // Report events continue to reference the same report ids when the parent table is replaced.
            stmt.execute("PRAGMA foreign_keys = OFF");
            conn.setAutoCommit(false);
            try {
                long previousSequence = reportSequence(stmt);
                SortingRosterMigration.rebuild(conn, schema, REPORTS);
                SortingRosterMigration.recreateIndexes(conn, schema, REPORTS);
                restoreSequence(conn, previousSequence);
                verifyReportReferences(stmt);
                conn.commit();
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new DaoException("Could not protect the NAV reporting history", ex);
        }
    }

    private static boolean restrictsInvoiceDeletion(Connection conn) throws SQLException {
        try (var stmt = conn.createStatement(); var row = stmt.executeQuery("""
                SELECT on_delete FROM pragma_foreign_key_list('nav_invoice_reports')
                WHERE "table" = 'invoices' AND "from" = 'invoice_id' AND "to" = 'id'
                """)) {
            return row.next() && "RESTRICT".equals(row.getString(1));
        }
    }

    private static long reportSequence(Statement statement) throws SQLException {
        try (var row = statement.executeQuery("SELECT seq FROM sqlite_sequence WHERE name='nav_invoice_reports'")) {
            return row.next() ? row.getLong(1) : 0;
        }
    }

    /** A rebuilt table sees only its surviving rows, so SQLite may otherwise reuse a previously allocated id. */
    private static void restoreSequence(Connection conn, long sequence) throws SQLException {
        if (sequence == 0) return;
        try (var update = conn.prepareStatement("UPDATE sqlite_sequence SET seq=MAX(seq,?) WHERE name=?")) {
            update.setLong(1, sequence);
            update.setString(2, REPORTS);
            if (update.executeUpdate() > 0) return;
        }
        try (var insert = conn.prepareStatement("INSERT INTO sqlite_sequence(name,seq) VALUES (?,?)")) {
            insert.setString(1, REPORTS);
            insert.setLong(2, sequence);
            insert.executeUpdate();
        }
    }

    private static void verifyReportReferences(Statement stmt) throws SQLException {
        for (String table : List.of(REPORTS, "nav_report_events")) {
            try (var problem = stmt.executeQuery("PRAGMA foreign_key_check(" + table + ")")) {
                if (problem.next()) {
                    throw new SQLException("Invalid reference in " + table + " row " + problem.getLong(2));
                }
            }
        }
    }
}
