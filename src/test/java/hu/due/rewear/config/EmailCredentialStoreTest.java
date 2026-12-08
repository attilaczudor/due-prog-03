package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;
import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.EmailSettings;
import hu.due.rewear.service.BackupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmailCredentialStoreTest {
    private static final String SMTP = "smtp-secret-for-disposable-workspace";
    private static final String IMAP = "imap-secret-for-disposable-workspace";
    private static final String REVISION = "mail.credentials.revision";

    @TempDir
    Path tempDir;

    private DatabaseManager db;
    private SettingsDao settings;

    @BeforeEach
    void prepareWorkspace() {
        db = new DatabaseManager(tempDir.resolve("workspace.db"));
        new SchemaInitializer(db).initialize();
        settings = new SettingsDao(db);
    }

    private AppContext restart() {
        return new AppContext(db, new AppPreferences(tempDir.resolve("preferences.properties")),
                I18nManager.getInstance(), step -> { }, AppContext.InitialData.AWAIT_SETUP);
    }

    private void prepareLegacyPasswords() {
        settings.set(SettingsDao.KEY_MAIL_SMTP_PASS, SMTP);
        settings.set(SettingsDao.KEY_MAIL_IMAP_PASS, IMAP);
    }

    private Path credentialsFolder() {
        return tempDir.resolve(".workspace.db-mail-credentials");
    }

    @Test
    void startupMigratesBothPasswordsAndReusesTheirProtectedFileOnRestart() throws Exception {
        prepareLegacyPasswords();
        restart();
        assertTrue(settings.get(SettingsDao.KEY_MAIL_SMTP_PASS).isEmpty());
        assertTrue(settings.get(SettingsDao.KEY_MAIL_IMAP_PASS).isEmpty());
        assertTrue(SMTP.equals(settings.getEmailSettings().smtpPassword()));
        assertTrue(IMAP.equals(settings.getEmailSettings().imapPassword()));

        String revision = settings.get(REVISION).orElseThrow();
        Path file = credentialsFolder().resolve(revision + ".properties");
        assertTrue(Files.isRegularFile(file));
        if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(credentialsFolder()));
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
        }
        String bytes = Files.readString(db.getDatabasePath(), StandardCharsets.ISO_8859_1);
        assertFalse(bytes.contains(SMTP) || bytes.contains(IMAP));
        String description = settings.getEmailSettings().toString();
        assertFalse(description.contains(SMTP) || description.contains(IMAP));

        restart();
        assertEquals(revision, settings.get(REVISION).orElseThrow());
        assertTrue(SMTP.equals(settings.getEmailSettings().smtpPassword()));
        assertTrue(IMAP.equals(settings.getEmailSettings().imapPassword()));
    }

    @Test
    void migratedDatabaseRestoresOnThisWorkstationAndElsewhereWithoutTransportingSecrets() throws Exception {
        prepareLegacyPasswords();
        restart();

        Path archive = tempDir.resolve("portable.zip");
        var source = new BackupService(db);
        source.backupBundle(archive);

        source.restoreBundle(archive);
        assertTrue(SMTP.equals(settings.getEmailSettings().smtpPassword()));
        assertTrue(IMAP.equals(settings.getEmailSettings().imapPassword()));

        Path other = Files.createDirectory(tempDir.resolve("another-workstation"));
        var received = new DatabaseManager(other.resolve("workspace.db"));
        new SchemaInitializer(received).initialize();
        new BackupService(received).restoreBundle(archive);

        EmailSettings restored = new SettingsDao(received).getEmailSettings();
        assertEquals(EmailSettings.DEFAULT_SMTP_HOST, restored.smtpHost());
        assertEquals(EmailSettings.DEFAULT_IMAP_HOST, restored.imapHost());
        assertTrue(restored.smtpPassword().isEmpty());
        assertTrue(restored.imapPassword().isEmpty());
        assertFalse(Files.exists(other.resolve(credentialsFolder().getFileName())));
    }

    @Test
    void changedGatewayCannotReadPasswordForOriginalGateway() {
        settings.saveEmailSettings(EmailSettings.defaults().withPasswords(SMTP, IMAP));
        settings.set(SettingsDao.KEY_MAIL_SMTP_HOST, "new-smtp.example.test");

        EmailSettings changed = settings.getEmailSettings();
        assertEquals("new-smtp.example.test", changed.smtpHost());
        assertTrue(changed.smtpPassword().isEmpty());
        assertTrue(IMAP.equals(changed.imapPassword()));
    }

    @Test
    void aDatabaseFailureDuringSavePreservesPreviousCredentials() throws Exception {
        settings.saveEmailSettings(EmailSettings.defaults().withPasswords(SMTP, IMAP));
        String original = settings.get(REVISION).orElseThrow();
        try (var connection = db.getConnection(); var stmt = connection.createStatement()) {
            stmt.execute("""
                    CREATE TRIGGER reject_mail_revision BEFORE UPDATE ON app_settings
                    WHEN NEW.setting_key = 'mail.credentials.revision'
                    BEGIN SELECT RAISE(ABORT, 'disposable failure'); END
                    """);
        }

        assertThrows(DaoException.class, () -> settings.saveEmailSettings(
                EmailSettings.defaults().withPasswords("replacement", "replacement")));
        assertEquals(original, settings.get(REVISION).orElseThrow());
        assertTrue(SMTP.equals(settings.getEmailSettings().smtpPassword()));
        assertTrue(IMAP.equals(settings.getEmailSettings().imapPassword()));

        try (var connection = db.getConnection(); var stmt = connection.createStatement()) {
            stmt.execute("DROP TRIGGER reject_mail_revision");
        }
        settings.saveEmailSettings(EmailSettings.defaults().withPasswords("replacement", "replacement"));
        assertTrue("replacement".equals(settings.getEmailSettings().smtpPassword()));
        try (var files = Files.list(credentialsFolder())) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void startupPreservesLegacyPasswordsUntilProtectedStorageIsAvailable() throws Exception {
        prepareLegacyPasswords();
        Files.createFile(credentialsFolder());

        restart();
        assertTrue(settings.get(REVISION).isEmpty());
        assertTrue(SMTP.equals(settings.getEmailSettings().smtpPassword()));
        assertTrue(IMAP.equals(settings.getEmailSettings().imapPassword()));

        Files.delete(credentialsFolder());
        restart();
        assertTrue(settings.get(SettingsDao.KEY_MAIL_SMTP_PASS).isEmpty());
        assertTrue(settings.get(SettingsDao.KEY_MAIL_IMAP_PASS).isEmpty());
        assertTrue(settings.get(REVISION).isPresent());
        assertTrue(SMTP.equals(settings.getEmailSettings().smtpPassword()));
        assertTrue(IMAP.equals(settings.getEmailSettings().imapPassword()));
    }
}
