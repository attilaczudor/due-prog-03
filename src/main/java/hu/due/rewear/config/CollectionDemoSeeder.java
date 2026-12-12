package hu.due.rewear.config;

import hu.due.rewear.dao.CollectionDao;
import hu.due.rewear.dao.RoleDao;
import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.dao.UserDao;
import hu.due.rewear.model.CollectionContainer;
import hu.due.rewear.model.EmailSettings;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.RunState;
import hu.due.rewear.model.StopOutcome;
import hu.due.rewear.model.User;
import hu.due.rewear.model.Van;
import hu.due.rewear.util.BusinessClock;
import org.mindrot.jbcrypt.BCrypt;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** Five collection drivers with their vans and containers, for the demo workspace only. Added once. */
final class CollectionDemoSeeder {

    private static final String MARKER = "demo_collection_seeded";
    private static final String RUNS_MARKER = "demo_collection_runs_seeded";

    private record Driver(String familyName, String givenName, List<String> streets) { }

    private static final List<Driver> DRIVERS = List.of(
            new Driver("Balogh", "Péter", List.of("Vasmű út 12.", "Dózsa György út 45.", "Béke körút 3.")),
            new Driver("Farkas", "Zsolt", List.of("Táncsics Mihály utca 20.", "Kossuth Lajos utca 7.", "Október 23. tér 1.")),
            new Driver("Molnár", "Dénes", List.of("Római körút 32.", "Szórád Márton út 44.", "Március 15. tér 5.")),
            new Driver("Papp", "Richárd", List.of("Aranyvölgyi út 2.", "Gagarin tér 9.", "Építők útja 11.")),
            new Driver("Simon", "Norbert", List.of("Magyar út 18.", "Barátság útja 4.", "Venyimi út 6.")));

    private final DatabaseManager db;

    CollectionDemoSeeder(DatabaseManager db) {
        this.db = db;
    }

    void seedForDemoWorkspace() {
        SettingsDao settings = new SettingsDao(db);
        UserDao users = new UserDao(db);
        if (settings.get(MARKER).isPresent() || users.findByUsername("manager").isEmpty()) {
            return;
        }
        long role = new RoleDao(db).findByCode(RoleCode.COLLECTION_DRIVER).orElseThrow().id();
        String password = BCrypt.hashpw("collector123", BCrypt.gensalt(10));
        LocalDateTime now = BusinessClock.now();
        db.runInTransaction(conn -> {
            CollectionDao collection = new CollectionDao();
            EmailSettings mail = settings.getStoredEmailSettings(conn);
            int container = 1;
            for (int i = 0; i < DRIVERS.size(); i++) {
                Driver driver = DRIVERS.get(i);
                String username = "collector0" + (i + 1);
                if (taken(conn, username)) {
                    continue;
                }
                long id = users.insert(conn, username, password, driver.familyName() + " " + driver.givenName(),
                        role, true, now);
                users.updateEmail(conn, id, mail.generateUserEmail(driver.givenName(), driver.familyName(), username));
                collection.insertVan(conn, "RWR-10" + (i + 1), "Ford Transit", 1200, true, now);
                for (String street : driver.streets()) {
                    collection.insertContainer(conn, new CollectionContainer(0,
                            String.format("KT-%03d", container++), "2400 Dunaújváros, " + street,
                            null, null, id, null, true, null), now);
                }
            }
        });
        settings.set(MARKER, "1");
        seedRuns(settings, users);
    }

    /** A returned, an out and a planned run, so the Runs tab shows all three live states. Added once. */
    private void seedRuns(SettingsDao settings, UserDao users) {
        if (settings.get(RUNS_MARKER).isPresent() || users.findByUsername("collector01").isEmpty()) {
            return;
        }
        LocalDate today = BusinessClock.today();
        db.runInTransaction(conn -> {
            CollectionDao dao = new CollectionDao();
            List<Van> vans = dao.vans(conn).stream().filter(Van::active).toList();
            if (!vans.isEmpty()) {
                seedOneRun(conn, dao, users, "collector01", vans.get(0).id(), today.minusDays(1),
                        RunState.RETURNED);
                seedOneRun(conn, dao, users, "collector02", vans.get(Math.min(1, vans.size() - 1)).id(), today,
                        RunState.OUT);
                seedOneRun(conn, dao, users, "collector03", vans.get(Math.min(2, vans.size() - 1)).id(), today,
                        RunState.PLANNED);
            }
        });
        settings.set(RUNS_MARKER, "1");
    }

    private void seedOneRun(Connection conn, CollectionDao dao, UserDao users, String username, long vanId,
                            LocalDate day, RunState state) throws SQLException {
        Optional<User> driver = users.findByUsername(username);
        if (driver.isEmpty()) {
            return;
        }
        List<CollectionContainer> containers = dao.containersOf(conn, driver.get().id());
        if (containers.isEmpty()) {
            return;
        }
        LocalDateTime now = BusinessClock.now();
        long runId = dao.insertRun(conn, day, driver.get().id(), vanId, now);
        int order = 1;
        for (CollectionContainer container : containers) {
            dao.insertStop(conn, runId, container.id(), order++);
        }
        if (state == RunState.PLANNED) {
            return;
        }
        LocalDateTime departed = now.minusHours(4);
        LocalDateTime returned = state == RunState.RETURNED ? now.minusHours(1) : null;
        dao.updateRunState(conn, runId, state, departed,
                returned, returned == null ? null : new BigDecimal("38"), now);
        // The out run has its first stop marked; the returned run is fully emptied with one cash payment.
        List<CollectionStopId> stops = stopIds(conn, runId);
        int toMark = state == RunState.RETURNED ? stops.size() : 1;
        for (int i = 0; i < toMark; i++) {
            dao.markStop(conn, stops.get(i).id(), StopOutcome.EMPTIED, 3 + i, null, departed.plusMinutes(20L * i));
        }
        if (state == RunState.RETURNED && !stops.isEmpty()) {
            dao.insertPayment(conn, stops.get(0).id(), new BigDecimal("5000"), "HUF", "Közterület-fenntartó", "RW-0001", returned);
        }
    }

    private record CollectionStopId(long id) { }

    private static List<CollectionStopId> stopIds(Connection conn, long runId) throws SQLException {
        List<CollectionStopId> ids = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM collection_stops WHERE run_id = ? ORDER BY stop_order, id")) {
            ps.setLong(1, runId);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(new CollectionStopId(rs.getLong(1)));
                }
            }
        }
        return ids;
    }

    private static boolean taken(Connection conn, String username) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM users WHERE username = ?")) {
            ps.setString(1, username);
            try (var rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
