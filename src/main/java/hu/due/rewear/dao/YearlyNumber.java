package hu.due.rewear.dao;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Locale;

final class YearlyNumber {
    private YearlyNumber() {
    }

    static String next(Connection conn, String numbersQuery, String prefix) throws SQLException {
        // Compare numeric tails without SQLite's signed 64-bit cast. Older imported strings can have
        // extra leading zeros, more digits than the current format, or a wholly different suffix.
        BigInteger previous = BigInteger.ZERO;
        try (PreparedStatement ps = prepareQuery(conn, numbersQuery, prefix, false);
             var rows = ps.executeQuery()) {
            if (rows.next() && !rows.getString(1).isEmpty()) {
                previous = new BigInteger(rows.getString(1));
            }
        }
        return String.format(Locale.ROOT, "%s%04d", prefix, previous.add(BigInteger.ONE));
    }

    static PreparedStatement prepareQuery(Connection conn, String numbersQuery, String prefix, boolean explain)
            throws SQLException {
        String sql = (explain ? "EXPLAIN QUERY PLAN " : "") + """
                WITH suffixes AS (
                    SELECT substr(number, ?) AS suffix
                    FROM (%s) WHERE number GLOB ? AND instr(number, char(0)) = 0
                )
                SELECT ltrim(suffix, '0') AS significant
                FROM suffixes
                WHERE suffix <> '' AND suffix NOT GLOB '*[^0-9]*'
                ORDER BY length(significant) DESC, significant DESC
                LIMIT 1
                """.formatted(numbersQuery);
        PreparedStatement ps = conn.prepareStatement(sql);
        ps.setInt(1, prefix.length() + 1);
        ps.setString(2, prefix + "*");
        return ps;
    }
}
