package hu.due.rewear.dao;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.EmailCredentialStore;
import hu.due.rewear.model.CompanyProfile;
import hu.due.rewear.model.CurrencyCode;
import hu.due.rewear.model.EmailSettings;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Persists portable workspace settings inside SQLite ({@code app_settings}) so company profile
 * details, per-currency bank IBANs, and reference exchange rates travel alongside the database file.
 */
public final class SettingsDao {

    public static final String KEY_EUR_HUF_RATE = "fx.eur_huf";
    public static final String KEY_COMPANY_NAME = "company.name";
    public static final String KEY_COMPANY_ADDRESS = "company.address";
    private static final String KEY_COMPANY_STREET = "company.address.street";
    private static final String KEY_COMPANY_CITY = "company.address.city";
    private static final String KEY_COMPANY_POSTAL_CODE = "company.address.postal_code";
    public static final String KEY_COMPANY_TAX_NUMBER = "company.tax_number";
    public static final String KEY_COMPANY_EMAIL = "company.email";
    public static final String KEY_COMPANY_PHONE = "company.phone";
    public static final String PREFIX_COMPANY_IBAN = "company.iban.";
    public static final String KEY_MAIL_DOMAIN = "mail.domain";
    public static final String KEY_MAIL_SMTP_HOST = "mail.smtp.host";
    public static final String KEY_MAIL_SMTP_PORT = "mail.smtp.port";
    public static final String KEY_MAIL_SMTP_SECURITY = "mail.smtp.security";
    public static final String KEY_MAIL_SMTP_USER = "mail.smtp.user";
    public static final String KEY_MAIL_SMTP_PASS = "mail.smtp.pass";
    public static final String KEY_MAIL_IMAP_HOST = "mail.imap.host";
    public static final String KEY_MAIL_IMAP_PORT = "mail.imap.port";
    public static final String KEY_MAIL_IMAP_SECURITY = "mail.imap.security";
    public static final String KEY_MAIL_IMAP_USER = "mail.imap.user";
    public static final String KEY_MAIL_IMAP_PASS = "mail.imap.pass";
    public static final String KEY_MAIL_SIMULATION = "mail.simulation_mode";

    private static final String KEY_MAIL_CREDENTIAL_REVISION = "mail.credentials.revision";
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SettingsDao.class);

    private final DatabaseManager db;
    private final EmailCredentialStore mailCredentials;

    public SettingsDao(DatabaseManager db) {
        this.db = db;
        this.mailCredentials = new EmailCredentialStore(db.getDatabasePath());
    }

    public Optional<String> get(String key) {
        String sql = "SELECT setting_value FROM app_settings WHERE setting_key = ?";
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DaoException("Failed to read setting: " + key, e);
        }
    }

    public void set(String key, String value) {
        try (Connection conn = db.getConnection()) {
            set(conn, key, value);
        } catch (SQLException e) {
            throw new DaoException("Failed to write setting: " + key, e);
        }
    }

    public void set(Connection conn, String key, String value) throws SQLException {
        String sql = """
                INSERT INTO app_settings (setting_key, setting_value)
                VALUES (?, ?)
                ON CONFLICT(setting_key) DO UPDATE SET setting_value = excluded.setting_value
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    /** The real Online Számla setup. Secrets are not here; they live in the credential file. */
    public hu.due.rewear.model.NavSettings getNavSettings() {
        var fields = new java.util.EnumMap<hu.due.rewear.model.NavSettings.Field, String>(
                hu.due.rewear.model.NavSettings.Field.class);
        try (var conn = db.getConnection();
             var query = conn.prepareStatement(
                     "SELECT setting_key, setting_value FROM app_settings WHERE setting_key LIKE 'nav.%'");
             var rows = query.executeQuery()) {
            var lookup = new java.util.HashMap<String, String>();
            while (rows.next()) lookup.put(rows.getString(1), rows.getString(2));
            for (var field : hu.due.rewear.model.NavSettings.Field.values()) {
                String value = lookup.get("nav." + field.key());
                if (value != null) fields.put(field, value);
            }
            return new hu.due.rewear.model.NavSettings(fields);
        } catch (SQLException ex) {
            throw new DaoException("Could not load the NAV setup", ex);
        }
    }

    public void saveNavSettings(hu.due.rewear.model.NavSettings navSettings) {
        db.runInTransaction(conn -> {
            try (var query = conn.prepareStatement("""
                    INSERT INTO app_settings(setting_key, setting_value) VALUES(?, ?)
                    ON CONFLICT(setting_key) DO UPDATE SET setting_value = excluded.setting_value
                    """)) {
                for (var field : hu.due.rewear.model.NavSettings.Field.values()) {
                    upsertSetting(query, "nav." + field.key(), navSettings.value(field));
                }
            }
        });
    }

    public BigDecimal getEurToHufRate() {
        return get(KEY_EUR_HUF_RATE)
                .map(raw -> {
                    try {
                        BigDecimal v = CurrencyCode.parseAmount(raw);
                        return v.compareTo(BigDecimal.ZERO) > 0
                                ? v.setScale(2, RoundingMode.HALF_UP)
                                : CurrencyCode.DEFAULT_EUR_HUF_RATE;
                    } catch (Exception ignored) {
                        return CurrencyCode.DEFAULT_EUR_HUF_RATE;
                    }
                })
                .orElse(CurrencyCode.DEFAULT_EUR_HUF_RATE);
    }

    public void setEurToHufRate(BigDecimal rate) {
        if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("EUR/HUF exchange rate must be > 0.");
        }
        set(KEY_EUR_HUF_RATE, rate.setScale(2, RoundingMode.HALF_UP).toPlainString());
    }

    /** Loads the editable seller/issuer company profile and all per-currency IBANs in a single query. */
    public CompanyProfile getCompanyProfile() {
        String sql = "SELECT setting_key, setting_value FROM app_settings WHERE setting_key LIKE 'company.%'";
        String name = CompanyProfile.DEFAULT_NAME;
        String address = CompanyProfile.DEFAULT_ADDRESS;
        String street = null;
        String city = null;
        String postalCode = null;
        String tax = CompanyProfile.DEFAULT_TAX_NUMBER;
        String email = CompanyProfile.DEFAULT_EMAIL;
        String phone = CompanyProfile.DEFAULT_PHONE;
        Map<String, String> ibans = new LinkedHashMap<>();
        ibans.put("HUF", CompanyProfile.DEFAULT_IBAN_HUF);
        ibans.put("EUR", CompanyProfile.DEFAULT_IBAN_EUR);

        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String k = rs.getString("setting_key");
                String v = rs.getString("setting_value");
                if (k == null || v == null) continue;
                switch (k) {
                    case KEY_COMPANY_NAME -> { if (!v.isBlank()) name = v.trim(); }
                    case KEY_COMPANY_ADDRESS -> { if (!v.isBlank()) address = v.trim(); }
                    case KEY_COMPANY_STREET -> street = v;
                    case KEY_COMPANY_CITY -> city = v;
                    case KEY_COMPANY_POSTAL_CODE -> postalCode = v;
                    case KEY_COMPANY_TAX_NUMBER -> { if (!v.isBlank()) tax = v.trim(); }
                    case KEY_COMPANY_EMAIL -> { if (!v.isBlank()) email = v.trim(); }
                    case KEY_COMPANY_PHONE -> phone = v.trim();
                    default -> {
                        if (k.startsWith(PREFIX_COMPANY_IBAN)) {
                            String cur = k.substring(PREFIX_COMPANY_IBAN.length()).trim().toUpperCase(Locale.ROOT);
                            if (!cur.isEmpty()) {
                                ibans.put(cur, v.trim());
                            }
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw new DaoException("Failed to load company profile settings", e);
        }
        var addressParts = street != null || city != null || postalCode != null
                ? new CompanyProfile.Address(street, city, postalCode) : CompanyProfile.Address.fromLegacy(address);
        return new CompanyProfile(name, addressParts, tax, email, phone, ibans);
    }

    /** Atomically persists seller/issuer company profile details and per-currency bank IBANs. */
    public void saveCompanyProfile(CompanyProfile profile) {
        persistCompanyProfile(profile, true, true);
    }

    public void saveInvoiceCompanyProfile(String name, CompanyProfile.Address address, String taxNumber,
                                          Map<String, String> ibans) {
        saveInvoiceCompanyProfile(name, address, taxNumber, null, ibans);
    }

    public void saveInvoiceCompanyProfile(String name, CompanyProfile.Address address, String taxNumber,
                                          String email, Map<String, String> ibans) {
        persistCompanyProfile(new CompanyProfile(name, address, taxNumber, email, null, ibans), email != null, false);
    }

    private void persistCompanyProfile(CompanyProfile profile, boolean writeEmail, boolean writePhone) {
        if (profile == null) {
            throw new IllegalArgumentException("Company profile is required.");
        }
        String upsertSql = """
                INSERT INTO app_settings (setting_key, setting_value)
                VALUES (?, ?)
                ON CONFLICT(setting_key) DO UPDATE SET setting_value = excluded.setting_value
                """;
        db.runInTransaction(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(upsertSql)) {
                upsertSetting(ps, KEY_COMPANY_NAME, profile.name());
                upsertSetting(ps, KEY_COMPANY_ADDRESS, profile.address());
                upsertSetting(ps, KEY_COMPANY_STREET, profile.addressParts().street());
                upsertSetting(ps, KEY_COMPANY_CITY, profile.addressParts().city());
                upsertSetting(ps, KEY_COMPANY_POSTAL_CODE, profile.addressParts().postalCode());
                upsertSetting(ps, KEY_COMPANY_TAX_NUMBER, profile.taxNumber());
                if (writeEmail) upsertSetting(ps, KEY_COMPANY_EMAIL, profile.email());
                if (writePhone) upsertSetting(ps, KEY_COMPANY_PHONE, profile.phone());
                for (Map.Entry<String, String> entry : profile.ibansByCurrency().entrySet()) {
                    String cur = entry.getKey().trim().toUpperCase(Locale.ROOT);
                    upsertSetting(ps, PREFIX_COMPANY_IBAN + cur, entry.getValue().trim());
                }
            }
        });
    }

    /** Reads portable settings and the matching workstation passwords as one database snapshot. */
    public EmailSettings getEmailSettings() {
        return db.executeInTransaction(conn -> {
            var values = readMailSettings(conn);
            return withLocalCredentials(values, emailSettings(values));
        });
    }

    /** Reads database settings for address generation without opening the local credential file. */
    public EmailSettings getStoredEmailSettings(Connection conn) throws SQLException {
        return emailSettings(readMailSettings(conn));
    }

    private EmailSettings withLocalCredentials(Map<String, String> values, EmailSettings settings) {
        String revision = values.get(KEY_MAIL_CREDENTIAL_REVISION);
        return revision == null ? settings : mailCredentials.read(revision, settings);
    }

    private static Map<String, String> readMailSettings(Connection conn) throws SQLException {
        var values = new LinkedHashMap<String, String>();
        try (var stmt = conn.prepareStatement("SELECT setting_key, setting_value FROM app_settings WHERE setting_key LIKE 'mail.%'");
             var rows = stmt.executeQuery()) {
            while (rows.next()) values.put(rows.getString(1), rows.getString(2));
        }
        return values;
    }

    private static EmailSettings emailSettings(Map<String, String> values) {
        EmailSettings defaults = EmailSettings.defaults();
        String simulation = values.getOrDefault(KEY_MAIL_SIMULATION, "1").trim();
        return new EmailSettings(
                values.getOrDefault(KEY_MAIL_DOMAIN, defaults.companyDomain()),
                values.getOrDefault(KEY_MAIL_SMTP_HOST, defaults.smtpHost()),
                parsePort(values.getOrDefault(KEY_MAIL_SMTP_PORT, ""), defaults.smtpPort()),
                values.getOrDefault(KEY_MAIL_SMTP_SECURITY, defaults.smtpSecurity()),
                values.getOrDefault(KEY_MAIL_SMTP_USER, defaults.smtpUsername()),
                values.getOrDefault(KEY_MAIL_SMTP_PASS, ""),
                values.getOrDefault(KEY_MAIL_IMAP_HOST, defaults.imapHost()),
                parsePort(values.getOrDefault(KEY_MAIL_IMAP_PORT, ""), defaults.imapPort()),
                values.getOrDefault(KEY_MAIL_IMAP_SECURITY, defaults.imapSecurity()),
                values.getOrDefault(KEY_MAIL_IMAP_USER, defaults.imapUsername()),
                values.getOrDefault(KEY_MAIL_IMAP_PASS, ""),
                !"0".equals(simulation) && !"false".equalsIgnoreCase(simulation));
    }

    /** Copies old passwords to protected storage before deleting their SQLite settings. */
    public void migrateLegacyMailPasswords() {
        if (get(KEY_MAIL_SMTP_PASS).isEmpty() && get(KEY_MAIL_IMAP_PASS).isEmpty()) return;
        db.executeInImmediateTransaction(conn -> {
            var values = readMailSettings(conn);
            if (!values.containsKey(KEY_MAIL_SMTP_PASS) && !values.containsKey(KEY_MAIL_IMAP_PASS)) return null;
            var settings = withLocalCredentials(values, emailSettings(values));
            var migrated = settings.withPasswords(values.getOrDefault(KEY_MAIL_SMTP_PASS, settings.smtpPassword()),
                    values.getOrDefault(KEY_MAIL_IMAP_PASS, settings.imapPassword()));
            try (var stmt = conn.prepareStatement(MAIL_UPSERT)) {
                upsertSetting(stmt, KEY_MAIL_CREDENTIAL_REVISION, publishMailCredentials(migrated));
            }
            deleteLegacyMailPasswords(conn);
            return null;
        });
        discardUnusedMailCredentials();
    }

    private static final String MAIL_UPSERT = """
            INSERT INTO app_settings (setting_key, setting_value)
            VALUES (?, ?)
            ON CONFLICT(setting_key) DO UPDATE SET setting_value = excluded.setting_value
            """;

    public void saveEmailSettings(EmailSettings settings) {
        if (settings == null) {
            throw new IllegalArgumentException("Email settings are required.");
        }
        db.executeInImmediateTransaction(conn -> {
            String revision = publishMailCredentials(settings);
            try (var stmt = conn.prepareStatement(MAIL_UPSERT)) {
                upsertSetting(stmt, KEY_MAIL_DOMAIN, settings.companyDomain());
                upsertSetting(stmt, KEY_MAIL_SMTP_HOST, settings.smtpHost());
                upsertSetting(stmt, KEY_MAIL_SMTP_PORT, String.valueOf(settings.smtpPort()));
                upsertSetting(stmt, KEY_MAIL_SMTP_SECURITY, settings.smtpSecurity());
                upsertSetting(stmt, KEY_MAIL_SMTP_USER, settings.smtpUsername());
                upsertSetting(stmt, KEY_MAIL_IMAP_HOST, settings.imapHost());
                upsertSetting(stmt, KEY_MAIL_IMAP_PORT, String.valueOf(settings.imapPort()));
                upsertSetting(stmt, KEY_MAIL_IMAP_SECURITY, settings.imapSecurity());
                upsertSetting(stmt, KEY_MAIL_IMAP_USER, settings.imapUsername());
                upsertSetting(stmt, KEY_MAIL_SIMULATION, settings.simulationMode() ? "1" : "0");
                upsertSetting(stmt, KEY_MAIL_CREDENTIAL_REVISION, revision);
            }
            deleteLegacyMailPasswords(conn);
            return null;
        });
        discardUnusedMailCredentials();
    }

    private String publishMailCredentials(EmailSettings settings) {
        return settings.smtpPassword().isEmpty() && settings.imapPassword().isEmpty()
                ? "" : mailCredentials.publish(settings);
    }

    private void discardUnusedMailCredentials() {
        try {
            db.executeInImmediateTransaction(conn -> {
                mailCredentials.discardUnused(readMailSettings(conn).get(KEY_MAIL_CREDENTIAL_REVISION));
                return null;
            });
        } catch (DaoException ex) {
            // The change is already committed and its active file is still usable.
            LOG.warn("Could not clean up unused local mail credential revisions.");
        }
    }

    public static int deleteLegacyMailPasswords(Connection conn) throws SQLException {
        try (var stmt = conn.createStatement()) {
            stmt.execute("PRAGMA secure_delete = ON");
        }
        try (var stmt = conn.prepareStatement("DELETE FROM app_settings WHERE setting_key IN (?, ?)")) {
            stmt.setString(1, KEY_MAIL_SMTP_PASS);
            stmt.setString(2, KEY_MAIL_IMAP_PASS);
            return stmt.executeUpdate();
        }
    }

    private static int parsePort(String raw, int fallback) {
        try {
            int p = Integer.parseInt(raw.trim());
            return p > 0 && p <= 65535 ? p : fallback;
        } catch (Exception ex) {
            return fallback;
        }
    }

    private static void upsertSetting(PreparedStatement ps, String key, String val) throws SQLException {
        ps.setString(1, key);
        ps.setString(2, val != null ? val : "");
        ps.executeUpdate();
    }
}
