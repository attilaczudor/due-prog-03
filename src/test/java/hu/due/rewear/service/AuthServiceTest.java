package hu.due.rewear.service;

import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.DemoDataSeeder;
import hu.due.rewear.config.SchemaInitializer;
import hu.due.rewear.dao.DaoException;
import hu.due.rewear.dao.RoleDao;
import hu.due.rewear.dao.UserDao;
import hu.due.rewear.model.RoleCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthServiceTest {

    @TempDir
    Path tempDir;

    private DatabaseManager db;
    private UserDao userDao;
    private RoleDao roleDao;
    private SessionContext session;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        db = new DatabaseManager(tempDir.resolve("auth-test.db"));
        new SchemaInitializer(db).initialize();
        new DemoDataSeeder(db).seedIfEmpty();
        userDao = new UserDao(db);
        roleDao = new RoleDao(db);
        session = new SessionContext();
        authService = new AuthService(userDao, session, roleDao);
    }

    @Test
    void authenticatesDemoUsersAndEnforcesRbacMatrix() {
        // Operator permissions
        AuthService.AuthResult opRes = authService.login("operator", "operator123".toCharArray());
        assertTrue(opRes.isSuccess());
        assertFalse(session.isAdmin());
        assertFalse(session.canManageOrders());
        assertFalse(session.canManageLocationsAndDictionaries());
        assertFalse(session.canManageUsersAndMaintenance());

        // Manager permissions
        authService.logout();
        assertFalse(session.isAuthenticated());
        AuthService.AuthResult mgrRes = authService.login("manager", "manager123".toCharArray());
        assertTrue(mgrRes.isSuccess());
        assertFalse(session.isAdmin());
        assertTrue(session.canManageOrders());
        assertTrue(session.canManageLocationsAndDictionaries());
        assertFalse(session.canManageUsersAndMaintenance());

        // Admin permissions
        AuthService.AuthResult adminRes = authService.login("admin", "admin123".toCharArray());
        assertTrue(adminRes.isSuccess());
        assertTrue(session.isAdmin());
        assertTrue(session.canManageUsersAndMaintenance());
    }

    @Test
    void rejectsWrongPasswordAndInactiveUsers() {
        AuthService.AuthResult bad = authService.login("admin", "wrong".toCharArray());
        assertEquals(AuthService.AuthStatus.INVALID_CREDENTIALS, bad.status());
        assertFalse(session.isAuthenticated());

        long operatorRoleId = roleDao.findByCode(RoleCode.OPERATOR).orElseThrow().id();
        authService.login("admin", "admin123".toCharArray());
        authService.createUser("disabled_op", "secret123", "Disabled Operator", operatorRoleId, false);
        authService.logout();

        AuthService.AuthResult inactive = authService.login("disabled_op", "secret123".toCharArray());
        assertEquals(AuthService.AuthStatus.INACTIVE_USER, inactive.status());
    }

    @Test
    void failedLoginHidesInactiveAccountExistenceAndDoesNotLogUnknownUsername() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AuthService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            AuthService.AuthResult unknown = authService.login("AccidentalSecretPass!", "x".toCharArray());
            assertEquals(AuthService.AuthStatus.INVALID_CREDENTIALS, unknown.status());
            assertTrue(appender.list.stream().noneMatch(e -> e.getFormattedMessage().contains("AccidentalSecretPass!")),
                    "Unknown username input must not be echoed into log files");

            long operatorRoleId = roleDao.findByCode(RoleCode.OPERATOR).orElseThrow().id();
            authService.login("admin", "admin123".toCharArray());
            authService.createUser("disabled_probe", "correct123", "Disabled Probe", operatorRoleId, false);
            authService.logout();

            AuthService.AuthResult wrongPass = authService.login("disabled_probe", "wrongpass".toCharArray());
            assertEquals(AuthService.AuthStatus.INVALID_CREDENTIALS, wrongPass.status(),
                    "Wrong password on an inactive account must not disclose that the account exists");

            AuthService.AuthResult rightPass = authService.login("disabled_probe", "correct123".toCharArray());
            assertEquals(AuthService.AuthStatus.INACTIVE_USER, rightPass.status());
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void supportsPasswordChangeAndPersistsUiPreferences() {
        long adminId = userDao.findByUsername("admin").orElseThrow().id();
        assertFalse(authService.changePassword(adminId, "wrong", "newPass123"));
        assertTrue(authService.changePassword(adminId, "admin123", "newPass123"));

        assertTrue(authService.login("admin", "newPass123".toCharArray()).isSuccess());

        Path prefsFile = tempDir.resolve("app.properties");
        AppPreferences prefs = new AppPreferences(prefsFile);
        prefs.setLanguage("hu");
        prefs.setDarkTheme(true);

        AppPreferences reloaded = new AppPreferences(prefsFile);
        assertEquals("hu", reloaded.getLanguage());
        assertTrue(reloaded.isDarkTheme());
    }

    @Test
    void profileAndPasswordSaveTogetherAndRollBackTogether() throws Exception {
        var user = authService.login("manager", "manager123".toCharArray()).user();
        assertThrows(IllegalArgumentException.class,
                () -> authService.updateOwnProfile(user.id(), "bad handle", "Updated", "Manager",
                        null, null, null, "manager123", "new-demo-pass"));
        assertEquals(user.passwordHash(), userDao.findById(user.id()).orElseThrow().passwordHash());

        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TRIGGER reject_profile_change BEFORE UPDATE OF username ON users
                    BEGIN SELECT RAISE(ABORT, 'Simulated profile write failure'); END
                    """);
            assertThrows(DaoException.class, () -> authService.updateOwnProfile(user.id(), "new.manager", "Updated", "Manager",
                    "1234", null, null, "manager123", "new-demo-pass"));
            var afterFailure = userDao.findById(user.id()).orElseThrow();
            assertEquals(user.username(), afterFailure.username());
            assertEquals(user.passwordHash(), afterFailure.passwordHash());
            assertEquals(user.username(), session.requireCurrentUser().username());
            stmt.execute("DROP TRIGGER reject_profile_change");
        }

        assertThrows(IllegalArgumentException.class,
                () -> authService.updateOwnProfile(user.id(), "new.manager", "Updated", "Manager",
                        "1234", null, null, "wrong-current", "new-demo-pass"));
        assertEquals(user.username(), userDao.findById(user.id()).orElseThrow().username());

        var updated = authService.updateOwnProfile(user.id(), "new.manager", "Updated", "Manager",
                "1234", null, null, "manager123", "new-demo-pass");
        assertEquals("new.manager", updated.username());
        assertEquals("1234", updated.phone());
        assertEquals(updated.username(), session.requireCurrentUser().username());
        assertFalse(authService.login("new.manager", "manager123".toCharArray()).isSuccess());
        assertTrue(authService.login("new.manager", "new-demo-pass".toCharArray()).isSuccess());
    }

    @Test
    void profileSaveDoesNotOverwriteAConcurrentPasswordChange() {
        var user = authService.login("manager", "manager123".toCharArray()).user();
        String reset = authService.hashPassword("concurrent-reset");
        userDao.updatePasswordHash(user.id(), reset);

        assertFalse(userDao.updateAccountSettings(user.id(), "profile.candidate", "Updated", "Manager",
                null, null, null, user.passwordHash(), authService.hashPassword("stale-profile-update")));
        var stillCurrent = userDao.findById(user.id()).orElseThrow();
        assertEquals(user.username(), stillCurrent.username());
        assertEquals(reset, stillCurrent.passwordHash());
    }

    @Test
    void updatesOwnProfileAndProtectsSuperAdminRoleImmutability() {
        AuthService.AuthResult superLogin = authService.login("superadmin", "superadmin123".toCharArray());
        assertTrue(superLogin.isSuccess());
        assertEquals(RoleCode.SUPER_ADMIN, superLogin.user().roleCode());
        assertEquals("CA", superLogin.user().initials());
        assertEquals("Czudor Attila", superLogin.user().displayName());
        assertTrue(session.isSuperAdmin());
        assertTrue(session.isAdmin());

        long operatorRoleId = roleDao.findByCode(RoleCode.OPERATOR).orElseThrow().id();
        byte[] fakePng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A};
        // Attempt to change Super Admin role to Operator must be ignored (always stays SUPER_ADMIN)
        var updated = authService.updateOwnProfile(
                superLogin.user().id(),
                "superadmin",
                "Czudor",
                "Attila",
                "+36 30 555 0199",
                fakePng,
                operatorRoleId
        );

        assertEquals(RoleCode.SUPER_ADMIN, updated.roleCode());
        assertEquals("Czudor", updated.safeLastName());
        assertEquals("Attila", updated.safeFirstName());
        assertEquals("Czudor Attila", updated.fullName());
        assertEquals(superLogin.user().email(), updated.email());
        assertEquals("+36 30 555 0199", updated.phone());
        assertEquals(fakePng.length, updated.avatarPng().length);
        assertEquals(superLogin.user().email(), session.requireCurrentUser().email());

        // Verify separate Admin account has its own non-SuperAdmin identity and can change handle safely
        authService.logout();
        AuthService.AuthResult adminLogin = authService.login("admin", "admin123".toCharArray());
        assertTrue(adminLogin.isSuccess());
        assertEquals(RoleCode.ADMIN, adminLogin.user().roleCode());
        assertEquals("Szabó", adminLogin.user().safeLastName());
        assertEquals("Gábor", adminLogin.user().safeFirstName());
        assertEquals("Szabó Gábor", adminLogin.user().displayName());
        assertFalse(session.isSuperAdmin());
        assertTrue(session.isAdmin());

        var renamedAdmin = authService.updateOwnProfile(
                adminLogin.user().id(),
                "@gabor.szabo",
                "Szabó",
                "Gábor",
                null,
                null,
                null
        );
        assertEquals("gabor.szabo", renamedAdmin.username());
        assertEquals(adminLogin.user().email(), renamedAdmin.email());
        assertEquals("gabor.szabo", session.requireCurrentUser().username());
    }

    @Test
    void managedUserEditsEnforceEmailAndPasswordPermissions() {
        var operator = userDao.findByUsername("operator").orElseThrow();
        var superAdmin = userDao.findByUsername("superadmin").orElseThrow();
        var operatorRole = roleDao.findByCode(RoleCode.OPERATOR).orElseThrow();
        var superAdminRole = roleDao.findByCode(RoleCode.SUPER_ADMIN).orElseThrow();

        session.login(operator);
        assertThrows(IllegalArgumentException.class, () -> authService.updateManagedUser(
                operator.id(), "Changed", "Name", operatorRole, true, null, null, "newPassword".toCharArray()));

        session.login(userDao.findByUsername("admin").orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> authService.updateManagedUser(
                operator.id(), "Changed", "Name", operatorRole, true, null, "alternate@example.test", new char[0]));
        assertThrows(IllegalArgumentException.class, () -> authService.updateManagedUser(
                superAdmin.id(), superAdmin.safeLastName(), superAdmin.safeFirstName(), superAdminRole, true,
                null, null, "newPassword".toCharArray()));

        session.login(superAdmin);
        assertThrows(IllegalArgumentException.class, () -> authService.updateManagedUser(
                operator.id(), "Changed", "Name", operatorRole, true, null, "alternate@example.test",
                "short".toCharArray()));
        var unchanged = userDao.findById(operator.id()).orElseThrow();
        assertEquals(operator.email(), unchanged.email());
        assertEquals(operator.fullName(), unchanged.fullName());
        assertEquals(operator.passwordHash(), unchanged.passwordHash());

        authService.updateManagedUser(operator.id(), operator.safeLastName(), operator.safeFirstName(),
                operatorRole, true, operator.assignedStationId(), "alternate@example.test",
                "newPassword".toCharArray());
        assertEquals("alternate@example.test", userDao.findById(operator.id()).orElseThrow().email());
        assertTrue(authService.login("operator", "newPassword".toCharArray()).isSuccess());
    }
}
