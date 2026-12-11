package hu.due.rewear.dao;

import hu.due.rewear.model.CollectionContainer;
import hu.due.rewear.model.Van;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Vans and street containers. Every method works inside the caller's connection. */
public final class CollectionDao {

    private static final String CONTAINERS = """
            SELECT c.id, c.code, c.address, c.latitude, c.longitude, c.driver_id, u.full_name, c.active, c.note
            FROM collection_containers c
            LEFT JOIN users u ON u.id = c.driver_id
            """;

    public List<Van> vans(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, plate, name, payload_kg, active FROM collection_vans ORDER BY plate");
             ResultSet rs = ps.executeQuery()) {
            List<Van> vans = new ArrayList<>();
            while (rs.next()) {
                vans.add(new Van(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5) == 1));
            }
            return vans;
        }
    }

    public long insertVan(Connection conn, String plate, String name, int payloadKg, boolean active,
                          LocalDateTime now) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO collection_vans (plate, name, payload_kg, active, created_at) VALUES (?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, plate);
            ps.setString(2, name);
            ps.setString(3, String.valueOf(payloadKg));
            ps.setInt(4, active ? 1 : 0);
            ps.setString(5, DaoDateUtil.format(now));
            ps.executeUpdate();
            return generated(ps);
        }
    }

    public int updateVan(Connection conn, long id, String plate, String name, int payloadKg, boolean active)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE collection_vans SET plate = ?, name = ?, payload_kg = ?, active = ? WHERE id = ?")) {
            ps.setString(1, plate);
            ps.setString(2, name);
            ps.setString(3, String.valueOf(payloadKg));
            ps.setInt(4, active ? 1 : 0);
            ps.setLong(5, id);
            return ps.executeUpdate();
        }
    }

    public List<CollectionContainer> containers(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(CONTAINERS + " ORDER BY c.code");
             ResultSet rs = ps.executeQuery()) {
            return read(rs);
        }
    }

    /** What one driver looks after, without the containers taken out of use. */
    public List<CollectionContainer> containersOf(Connection conn, long driverId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                CONTAINERS + " WHERE c.driver_id = ? AND c.active = 1 ORDER BY c.code")) {
            ps.setLong(1, driverId);
            try (ResultSet rs = ps.executeQuery()) {
                return read(rs);
            }
        }
    }

    public Optional<CollectionContainer> containerByCode(Connection conn, String code) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(CONTAINERS + " WHERE c.code = ?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                return read(rs).stream().findFirst();
            }
        }
    }

    public long insertContainer(Connection conn, CollectionContainer container, LocalDateTime now)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO collection_containers (code, address, latitude, longitude, driver_id, active, note,
                                                   created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            bind(ps, container);
            ps.setString(8, DaoDateUtil.format(now));
            ps.setString(9, DaoDateUtil.format(now));
            ps.executeUpdate();
            return generated(ps);
        }
    }

    public int updateContainer(Connection conn, CollectionContainer container, LocalDateTime now)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE collection_containers SET code = ?, address = ?, latitude = ?, longitude = ?,
                       driver_id = ?, active = ?, note = ?, updated_at = ? WHERE id = ?
                """)) {
            bind(ps, container);
            ps.setString(8, DaoDateUtil.format(now));
            ps.setLong(9, container.id());
            return ps.executeUpdate();
        }
    }

    private static void bind(PreparedStatement ps, CollectionContainer container) throws SQLException {
        ps.setString(1, container.code());
        ps.setString(2, container.address());
        ps.setString(3, plain(container.latitude()));
        ps.setString(4, plain(container.longitude()));
        if (container.driverId() == null) {
            ps.setNull(5, Types.INTEGER);
        } else {
            ps.setLong(5, container.driverId());
        }
        ps.setInt(6, container.active() ? 1 : 0);
        ps.setString(7, container.note());
    }

    private static String plain(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }

    private static List<CollectionContainer> read(ResultSet rs) throws SQLException {
        List<CollectionContainer> containers = new ArrayList<>();
        while (rs.next()) {
            String latitude = rs.getString(4);
            String longitude = rs.getString(5);
            long driver = rs.getLong(6);
            Long driverId = rs.wasNull() ? null : driver;
            containers.add(new CollectionContainer(rs.getLong(1), rs.getString(2), rs.getString(3),
                    latitude == null ? null : new BigDecimal(latitude),
                    longitude == null ? null : new BigDecimal(longitude),
                    driverId, rs.getString(7), rs.getInt(8) == 1, rs.getString(9)));
        }
        return containers;
    }

    private static long generated(PreparedStatement ps) throws SQLException {
        try (ResultSet keys = ps.getGeneratedKeys()) {
            keys.next();
            return keys.getLong(1);
        }
    }
}
