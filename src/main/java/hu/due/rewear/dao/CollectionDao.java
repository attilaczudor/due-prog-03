package hu.due.rewear.dao;

import hu.due.rewear.model.CollectionContainer;
import hu.due.rewear.model.CollectionRun;
import hu.due.rewear.model.CollectionStop;
import hu.due.rewear.model.RunPayment;
import hu.due.rewear.model.RunState;
import hu.due.rewear.model.StopOutcome;
import hu.due.rewear.model.Van;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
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

    // ------------------------------------------------------------------ runs, stops and payments

    private static final String RUNS = """
            SELECT r.id, r.run_day, r.driver_id, u.full_name, r.van_id, v.plate, v.payload_kg, r.state,
                   r.departed_at, r.returned_at, r.distance_km, r.note,
                   (SELECT COUNT(*) FROM collection_stops s WHERE s.run_id = r.id) AS stops,
                   (SELECT COUNT(*) FROM collection_stops s WHERE s.run_id = r.id AND s.outcome IS NOT NULL) AS marked
            FROM collection_runs r
            JOIN users u ON u.id = r.driver_id
            JOIN collection_vans v ON v.id = r.van_id
            """;

    public List<CollectionRun> runs(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(RUNS + " ORDER BY r.run_day DESC, r.id DESC");
             ResultSet rs = ps.executeQuery()) {
            return readRuns(rs);
        }
    }

    public List<CollectionRun> runsOf(Connection conn, long driverId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                RUNS + " WHERE r.driver_id = ? ORDER BY r.run_day DESC, r.id DESC")) {
            ps.setLong(1, driverId);
            try (ResultSet rs = ps.executeQuery()) {
                return readRuns(rs);
            }
        }
    }

    public Optional<CollectionRun> runById(Connection conn, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(RUNS + " WHERE r.id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return readRuns(rs).stream().findFirst();
            }
        }
    }

    /** True when the driver or the van already has a run that is planned, out, or back but not yet received. */
    public boolean hasOpenRun(Connection conn, long driverId, long vanId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*) FROM collection_runs
                WHERE state IN ('PLANNED', 'OUT', 'RETURNED') AND (driver_id = ? OR van_id = ?)
                """)) {
            ps.setLong(1, driverId);
            ps.setLong(2, vanId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1) > 0;
            }
        }
    }

    public long insertRun(Connection conn, LocalDate day, long driverId, long vanId, LocalDateTime now)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO collection_runs (run_day, driver_id, van_id, state, created_at, updated_at)
                VALUES (?, ?, ?, 'PLANNED', ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, day.toString());
            ps.setLong(2, driverId);
            ps.setLong(3, vanId);
            ps.setString(4, DaoDateUtil.format(now));
            ps.setString(5, DaoDateUtil.format(now));
            ps.executeUpdate();
            return generated(ps);
        }
    }

    public void insertStop(Connection conn, long runId, long containerId, int order) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO collection_stops (run_id, container_id, stop_order) VALUES (?, ?, ?)")) {
            ps.setLong(1, runId);
            ps.setLong(2, containerId);
            ps.setInt(3, order);
            ps.executeUpdate();
        }
    }

    public int updateRunState(Connection conn, long id, RunState state, LocalDateTime departedAt,
                              LocalDateTime returnedAt, BigDecimal distanceKm, LocalDateTime now)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE collection_runs SET state = ?, departed_at = ?, returned_at = ?, distance_km = ?,
                       updated_at = ? WHERE id = ?
                """)) {
            ps.setString(1, state.name());
            ps.setString(2, departedAt == null ? null : DaoDateUtil.format(departedAt));
            ps.setString(3, returnedAt == null ? null : DaoDateUtil.format(returnedAt));
            ps.setString(4, distanceKm == null ? null : distanceKm.toPlainString());
            ps.setString(5, DaoDateUtil.format(now));
            ps.setLong(6, id);
            return ps.executeUpdate();
        }
    }

    public List<CollectionStop> stopsOf(Connection conn, long runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT s.id, s.run_id, s.container_id, c.code, c.address, c.latitude, c.longitude, s.stop_order,
                       s.outcome, s.bags, s.marked_at, s.note
                FROM collection_stops s JOIN collection_containers c ON c.id = s.container_id
                WHERE s.run_id = ? ORDER BY s.stop_order, s.id
                """)) {
            ps.setLong(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                List<CollectionStop> stops = new ArrayList<>();
                while (rs.next()) {
                    String outcome = rs.getString(9);
                    int bagsValue = rs.getInt(10);
                    // wasNull() reports the column just read, so capture it before any other getter runs.
                    Integer bags = rs.wasNull() ? null : bagsValue;
                    String markedAt = rs.getString(11);
                    stops.add(new CollectionStop(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                            rs.getString(5), decimal(rs.getString(6)), decimal(rs.getString(7)), rs.getInt(8),
                            outcome == null ? null : StopOutcome.valueOf(outcome),
                            bags,
                            markedAt == null ? null : DaoDateUtil.parse(markedAt), rs.getString(12)));
                }
                return stops;
            }
        }
    }

    public int markStop(Connection conn, long stopId, StopOutcome outcome, Integer bags, String note,
                        LocalDateTime markedAt) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE collection_stops SET outcome = ?, bags = ?, note = ?, marked_at = ? WHERE id = ?")) {
            ps.setString(1, outcome.name());
            if (bags == null) {
                ps.setNull(2, Types.INTEGER);
            } else {
                ps.setInt(2, bags);
            }
            ps.setString(3, note);
            ps.setString(4, DaoDateUtil.format(markedAt));
            ps.setLong(5, stopId);
            return ps.executeUpdate();
        }
    }

    public Optional<Long> runOfStop(Connection conn, long stopId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT run_id FROM collection_stops WHERE id = ?")) {
            ps.setLong(1, stopId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getLong(1)) : Optional.empty();
            }
        }
    }

    public void insertPayment(Connection conn, long stopId, BigDecimal amount, String currency, String paidTo,
                              String receiptNumber, LocalDateTime now) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO collection_run_payments (stop_id, paid_amount, currency, paid_to, receipt_number, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, stopId);
            ps.setString(2, amount.toPlainString());
            ps.setString(3, currency);
            ps.setString(4, paidTo);
            ps.setString(5, receiptNumber);
            ps.setString(6, DaoDateUtil.format(now));
            ps.executeUpdate();
        }
    }

    public List<RunPayment> paymentsOf(Connection conn, long runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT p.id, p.stop_id, c.code, p.paid_amount, p.currency, p.paid_to, p.receipt_number, p.created_at
                FROM collection_run_payments p
                JOIN collection_stops s ON s.id = p.stop_id
                JOIN collection_containers c ON c.id = s.container_id
                WHERE s.run_id = ? ORDER BY p.created_at, p.id
                """)) {
            ps.setLong(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                List<RunPayment> payments = new ArrayList<>();
                while (rs.next()) {
                    payments.add(new RunPayment(rs.getLong(1), rs.getLong(2), rs.getString(3),
                            new BigDecimal(rs.getString(4)), rs.getString(5), rs.getString(6), rs.getString(7),
                            DaoDateUtil.parse(rs.getString(8))));
                }
                return payments;
            }
        }
    }

    private static List<CollectionRun> readRuns(ResultSet rs) throws SQLException {
        List<CollectionRun> runs = new ArrayList<>();
        while (rs.next()) {
            String departed = rs.getString(9);
            String returned = rs.getString(10);
            runs.add(new CollectionRun(rs.getLong(1), LocalDate.parse(rs.getString(2)), rs.getLong(3),
                    rs.getString(4), rs.getLong(5), rs.getString(6), Integer.parseInt(rs.getString(7)),
                    RunState.valueOf(rs.getString(8)),
                    departed == null ? null : DaoDateUtil.parse(departed),
                    returned == null ? null : DaoDateUtil.parse(returned),
                    decimal(rs.getString(11)), rs.getString(12), rs.getInt(13), rs.getInt(14)));
        }
        return runs;
    }

    private static BigDecimal decimal(String value) {
        return value == null ? null : new BigDecimal(value);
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
