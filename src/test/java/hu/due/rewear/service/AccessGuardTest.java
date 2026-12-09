package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The accounts, the restore and the demo's published passwords are guarded by the services, not by which
 * buttons a screen happens to show.
 *
 * <p>The audit after pass 32 found the Admin screen to be an escalation path: account creation checked
 * nothing, an administrator could make themselves super administrator through their own profile, and any
 * administrator could restore a bundle carrying a super-administrator account with a password they chose.
 * It also found the demo seeder willing to add twenty-nine accounts with published passwords to a company
 * workspace that happened to have one demo-looking account.
 */
class AccessGuardTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;

    @BeforeEach
    void setUp() {
        ctx = open();
    }

    private AppContext open() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        return new AppContext(new DatabaseManager(tempDir.resolve("access.db")),
                new AppPreferences(tempDir.resolve("app.properties")), i18n);
    }

    private long roleId(RoleCode code) {
        return ctx.getRoleDao().findByCode(code).orElseThrow().id();
    }

    private void loginAs(String username) {
        User user = ctx.getUserDao().findByUsername(username).orElseThrow();
        ctx.getSession().login(user);
    }

    @Test
    void someoneWhoDoesNotManageUsersCannotCreateAnAccount() {
        loginAs("manager");

        assertThrows(IllegalArgumentException.class, () -> ctx.getAuthService()
                .createUser("newhand", "secret123", "New Hand", roleId(RoleCode.OPERATOR), true));
        assertTrue(ctx.getUserDao().findByUsername("newhand").isEmpty());
    }

    @Test
    void anAdministratorCreatesAccountsButNotTheOneAboveThem() {
        loginAs("admin");

        ctx.getAuthService().createUser("newhand", "secret123", "New Hand", roleId(RoleCode.OPERATOR), true);
        assertTrue(ctx.getUserDao().findByUsername("newhand").isPresent());

        assertThrows(IllegalArgumentException.class, () -> ctx.getAuthService()
                .createUser("second_root", "secret123", "Second Root", roleId(RoleCode.SUPER_ADMIN), true));
        assertTrue(ctx.getUserDao().findByUsername("second_root").isEmpty());
    }

    @Test
    void anAdministratorCannotMakeThemselvesSuperAdministrator() {
        loginAs("admin");
        User admin = ctx.getUserDao().findByUsername("admin").orElseThrow();

        assertThrows(IllegalArgumentException.class, () -> ctx.getAuthService().updateOwnProfile(
                admin.id(), null, admin.safeLastName(), admin.safeFirstName(), null, null,
                roleId(RoleCode.SUPER_ADMIN)));
        assertEquals(RoleCode.ADMIN, ctx.getUserDao().findById(admin.id()).orElseThrow().roleCode());
    }

    @Test
    void onlyTheSuperAdministratorRestoresABackup() throws Exception {
        Path bundle = tempDir.resolve("backup.zip");
        loginAs("superadmin");
        ctx.getBackupService().backupBundle(bundle);
        assertTrue(Files.exists(bundle));

        loginAs("admin");
        assertThrows(IllegalStateException.class, () -> ctx.getBackupService().restoreBundle(bundle),
                "A restore replaces every account; an administrator could bring their own super administrator");
        assertThrows(IllegalStateException.class, () -> ctx.getBackupService().restoreDatabase(bundle));
    }

    @Test
    void aCompanyWorkspaceIsNeverToppedUpWithTheDemoAccounts() throws Exception {
        // A company workspace with the demo's station-manager account still on its published password: the
        // seeder's own gate passes. Clear its "already seeded" marker so it would run, and reopen.
        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (Statement st = conn.createStatement()) {
                st.execute("UPDATE app_settings SET setting_value = 'COMPANY' WHERE setting_key = 'workspace.mode'");
                st.execute("DELETE FROM app_settings WHERE setting_key = 'demo.sorting.seeded'");
            }
        });

        ctx = open();

        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM app_settings WHERE setting_key = 'demo.sorting.seeded'")) {
                rs.next();
                assertEquals(0, rs.getInt(1), "The demo seeder ran in a company workspace");
            }
        });
        assertFalse(ctx.getOnboardingService().isDemoWorkspace());
    }

    @Test
    void anExportedCellCannotRunAsASpreadsheetFormula() {
        assertEquals("'=HYPERLINK(\"http://x/\",\"click\")",
                CsvExportService.neutralise("=HYPERLINK(\"http://x/\",\"click\")"));
        assertEquals("'@SUM(A1)", CsvExportService.neutralise("@SUM(A1)"));
        assertEquals("'+cmd", CsvExportService.neutralise("+cmd"));
        assertEquals("'-2+3", CsvExportService.neutralise("-2+3"));
        assertEquals("'\tTAB", CsvExportService.neutralise("\tTAB"));
        assertEquals("-12.50", CsvExportService.neutralise("-12.50"), "A negative amount stays a number");
        assertEquals("1,250", CsvExportService.neutralise("1,250"));
        assertEquals("Textil Kft.", CsvExportService.neutralise("Textil Kft."));
        assertEquals("", CsvExportService.neutralise(""));
    }
}
