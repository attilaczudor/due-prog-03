package hu.due.rewear.dao;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.model.VatCheck;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/** Answers of the EU VAT register. Rows are only added: an older answer stays evidence of its day. */
public final class VatCheckDao {

    private final DatabaseManager db;

    public VatCheckDao(DatabaseManager db) {
        this.db = db;
    }

    public VatCheck insert(Long customerId, String vatNumber, boolean valid, String consultationNumber,
                           String registeredName, String registeredAddress, LocalDateTime checkedAt, long userId) {
        String sql = """
                INSERT INTO vat_checks (customer_id, vat_number, valid, consultation_number, registered_name,
                                        registered_address, checked_at, checked_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            if (customerId == null) {
                ps.setNull(1, Types.INTEGER);
            } else {
                ps.setLong(1, customerId);
            }
            ps.setString(2, vatNumber);
            ps.setInt(3, valid ? 1 : 0);
            ps.setString(4, consultationNumber);
            ps.setString(5, registeredName);
            ps.setString(6, registeredAddress);
            ps.setString(7, DaoDateUtil.format(checkedAt));
            ps.setLong(8, userId);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return new VatCheck(keys.getLong(1), customerId, vatNumber, valid, consultationNumber,
                        registeredName, registeredAddress, checkedAt);
            }
        } catch (SQLException e) {
            throw new DaoException("Failed to keep the VAT check of " + vatNumber, e);
        }
    }

    /** The newest answer for every number ever asked about. */
    public Map<String, VatCheck> latestByNumber() {
        String sql = """
                SELECT id, customer_id, vat_number, valid, consultation_number, registered_name,
                       registered_address, checked_at
                FROM vat_checks ORDER BY checked_at, id
                """;
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            Map<String, VatCheck> latest = new LinkedHashMap<>();
            while (rs.next()) {
                long customer = rs.getLong(2);
                Long customerId = rs.wasNull() ? null : customer;
                latest.put(rs.getString(3), new VatCheck(rs.getLong(1), customerId, rs.getString(3),
                        rs.getInt(4) == 1, rs.getString(5), rs.getString(6), rs.getString(7),
                        DaoDateUtil.parse(rs.getString(8))));
            }
            return latest;
        } catch (SQLException e) {
            throw new DaoException("Failed to read the VAT checks", e);
        }
    }
}
