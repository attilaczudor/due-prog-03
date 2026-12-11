package hu.due.rewear.config;

import hu.due.rewear.dao.RoleDao;
import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.dao.UserDao;
import hu.due.rewear.model.EmailSettings;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.util.BusinessClock;
import org.mindrot.jbcrypt.BCrypt;

/** One accountant for the demo workspace only. Added once. */
final class AccountantDemoSeeder {

    private static final String MARKER = "demo_accountant_seeded";
    private static final String USERNAME = "accountant";

    private final DatabaseManager db;

    AccountantDemoSeeder(DatabaseManager db) {
        this.db = db;
    }

    void seedForDemoWorkspace() {
        SettingsDao settings = new SettingsDao(db);
        UserDao users = new UserDao(db);
        if (settings.get(MARKER).isPresent() || users.findByUsername("manager").isEmpty()) {
            return;
        }
        if (users.findByUsername(USERNAME).isEmpty()) {
            long role = new RoleDao(db).findByCode(RoleCode.ACCOUNTANT).orElseThrow().id();
            String password = BCrypt.hashpw("accountant123", BCrypt.gensalt(10));
            db.runInTransaction(conn -> {
                EmailSettings mail = settings.getStoredEmailSettings(conn);
                long id = users.insert(conn, USERNAME, password, "Kovács Ilona", role, true, BusinessClock.now());
                users.updateEmail(conn, id, mail.generateUserEmail("Ilona", "Kovács", USERNAME));
            });
        }
        settings.set(MARKER, "1");
    }
}
