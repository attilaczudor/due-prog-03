package hu.due.rewear.config;

import hu.due.rewear.dao.CollectionDao;
import hu.due.rewear.dao.RoleDao;
import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.dao.UserDao;
import hu.due.rewear.model.CollectionContainer;
import hu.due.rewear.model.EmailSettings;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.util.BusinessClock;
import org.mindrot.jbcrypt.BCrypt;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

/** Five collection drivers with their vans and containers, for the demo workspace only. Added once. */
final class CollectionDemoSeeder {

    private static final String MARKER = "demo_collection_seeded";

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
