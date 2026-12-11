package hu.due.rewear.dao;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.model.CountryDirectory;
import hu.due.rewear.model.CurrencyDef;
import hu.due.rewear.model.TaxType;
import hu.due.rewear.model.VatTreatment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Manages configurable Invoice Settings: VAT / Tax Types ({@code tax_types})
 * and operating Currencies ({@code currencies}).
 */
public final class FinanceConfigDao {

    private enum CodeType {
        TAX_TYPE("tax_types", "SELECT 1 FROM invoices WHERE upper(trim(tax_type_code)) = upper(trim(?1)) LIMIT 1"),
        CURRENCY("currencies", """
                SELECT 1 FROM invoices WHERE upper(trim(currency)) = upper(trim(?1))
                UNION ALL
                SELECT 1 FROM orders WHERE upper(trim(currency)) = upper(trim(?1))
                UNION ALL
                SELECT 1 FROM bank_accounts WHERE upper(trim(currency)) = upper(trim(?1))
                UNION ALL
                SELECT 1 FROM customers WHERE upper(trim(preferred_currency)) = upper(trim(?1))
                UNION ALL
                SELECT 1 FROM purchase_lots WHERE upper(trim(currency)) = upper(trim(?1))
                UNION ALL
                SELECT 1 FROM app_settings WHERE setting_key = ?2 COLLATE NOCASE AND trim(setting_value) <> ''
                LIMIT 1
                """);

        private final String table;
        private final String references;

        CodeType(String table, String references) {
            this.table = table;
            this.references = references;
        }
    }

    public static final class ReferencedCodeException extends IllegalStateException
            implements LocalizedError {
        private final String code;

        private ReferencedCodeException(String code) {
            super("Existing records reference " + code + ".");
            this.code = code;
        }

        public String code() { return code; }

        @Override
        public String messageKey() {
            return "error.referenced_code";
        }

        @Override
        public Object[] messageArgs() {
            return new Object[0];
        }
    }

    private final DatabaseManager db;

    public FinanceConfigDao(DatabaseManager db) {
        this.db = db;
    }

    // --- Tax Types ---

    public List<TaxType> findTaxTypes(boolean activeOnly) {
        String sql = "SELECT id, code, name_en, name_hu, rate_percent, country_scope, active FROM tax_types "
                + (activeOnly ? "WHERE active = 1 " : "")
                + "ORDER BY CASE country_scope WHEN 'HU' THEN 1 WHEN 'EU' THEN 2 WHEN 'NON_EU' THEN 3 ELSE 4 END, rate_percent DESC, code";
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<TaxType> list = new ArrayList<>();
            while (rs.next()) {
                list.add(mapTaxType(rs));
            }
            return list;
        } catch (SQLException e) {
            throw new DaoException("Failed to list tax types", e);
        }
    }

    public Optional<TaxType> findTaxTypeByCode(String code) {
        try (Connection conn = db.getConnection()) {
            return findTaxTypeByCode(conn, code);
        } catch (SQLException e) {
            throw new DaoException("Failed to find tax type: " + code, e);
        }
    }

    public Optional<TaxType> findTaxTypeByCode(Connection conn, String code) throws SQLException {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT id, code, name_en, name_hu, rate_percent, country_scope, active FROM tax_types WHERE upper(code) = upper(?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, code.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapTaxType(rs)) : Optional.empty();
            }
        }
    }

    /**
     * Resolves the default VAT/tax type for a customer's country:
     * Hungary (HU) -> HU-27 (27%), other European Union countries (AT, SK, DE, ...) -> EU-0 (0%),
     * outside EU -> EXPORT-0 (0%).
     */
    public TaxType resolveDefaultTaxTypeForCountry(String countryCode) {
        String scope = CountryDirectory.taxScopeForCountry(countryCode);
        List<TaxType> active = findTaxTypes(true);
        // 1. Prefer exact country_scope match (HU -> highest standard rate HU-27; EU/NON_EU -> 0% exempt)
        for (TaxType t : active) {
            if (scope.equalsIgnoreCase(t.countryScope())) {
                return t;
            }
        }
        // 2. Fallback: EU-0 for non-HU, HU-27 for HU, or first active
        if (!"HU".equals(scope)) {
            for (TaxType t : active) {
                if (t.ratePercent().compareTo(BigDecimal.ZERO) == 0) {
                    return t;
                }
            }
        }
        return active.isEmpty()
                ? new TaxType(0, "HU".equals(scope) ? "HU-27" : "EU-0",
                "HU".equals(scope) ? "Hungarian Standard VAT (27%)" : "Intra-EU B2B Reverse Charge (0%)",
                "HU".equals(scope) ? "Belföldi ÁFA (27%)" : "EU közösségen belüli adómentes (0%)",
                "HU".equals(scope) ? new BigDecimal("27.00") : BigDecimal.ZERO, scope, true)
                : active.get(0);
    }

    private static final String VAT_TREATMENT_KEY = "invoice_vat_treatment";

    /** The company's VAT treatment; ordinary VAT until somebody chooses otherwise. */
    public VatTreatment vatTreatment() {
        return new SettingsDao(db).get(VAT_TREATMENT_KEY)
                .flatMap(value -> java.util.Arrays.stream(VatTreatment.values())
                        .filter(treatment -> treatment.name().equals(value)).findFirst())
                .orElse(VatTreatment.NORMAL);
    }

    public void saveVatTreatment(VatTreatment treatment) {
        new SettingsDao(db).set(VAT_TREATMENT_KEY, treatment.name());
    }

    /** The VAT type a sales invoice starts with: the company's treatment, otherwise the buyer's country. */
    public TaxType resolveSalesTaxType(String countryCode) {
        String code = vatTreatment().taxCode();
        return java.util.Optional.ofNullable(code)
                .flatMap(this::findTaxTypeByCode)
                .filter(TaxType::active)
                .orElseGet(() -> resolveDefaultTaxTypeForCountry(countryCode));
    }

    public long insertTaxType(String code, String nameEn, String nameHu, BigDecimal ratePercent, String countryScope) {
        String normCode = normalizeCode(code);
        String scope = normalizeScope(countryScope);
        if (ratePercent == null || ratePercent.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Tax rate must be >= 0.");
        }
        String sql = """
                INSERT INTO tax_types (code, name_en, name_hu, rate_percent, country_scope, active)
                VALUES (?, ?, ?, ?, ?, 1)
                """;
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, normCode);
            ps.setString(2, nameEn.trim());
            ps.setString(3, nameHu.trim());
            ps.setDouble(4, ratePercent.setScale(2, RoundingMode.HALF_UP).doubleValue());
            ps.setString(5, scope);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
                throw new SQLException("No key returned for tax_types insert");
            }
        } catch (SQLException e) {
            throw new DaoException("Failed to insert tax type: " + e.getMessage(), e);
        }
    }

    public void updateTaxType(long id, String code, String nameEn, String nameHu,
                              BigDecimal ratePercent, String countryScope, boolean active) {
        String normCode = normalizeCode(code);
        String scope = normalizeScope(countryScope);
        if (ratePercent == null || ratePercent.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Tax rate must be >= 0.");
        }
        String sql = """
                UPDATE tax_types
                SET code = ?, name_en = ?, name_hu = ?, rate_percent = ?, country_scope = ?, active = ?
                WHERE id = ?
                """;
        db.executeInImmediateTransaction(conn -> {
            String savedCode = checkCodeChange(conn, CodeType.TAX_TYPE, id, normCode);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, savedCode);
                ps.setString(2, nameEn.trim());
                ps.setString(3, nameHu.trim());
                ps.setDouble(4, ratePercent.setScale(2, RoundingMode.HALF_UP).doubleValue());
                ps.setString(5, scope);
                ps.setInt(6, active ? 1 : 0);
                ps.setLong(7, id);
                ps.executeUpdate();
            }
            return null;
        });
    }

    public boolean isTaxTypeReferenced(String code) {
        return isReferenced(CodeType.TAX_TYPE, code);
    }

    public void deleteTaxType(long id) {
        deleteCode(CodeType.TAX_TYPE, id);
    }

    // --- Currencies ---

    public List<CurrencyDef> findCurrencies(boolean activeOnly) {
        String sql = "SELECT id, code, name_en, name_hu, symbol, decimal_places, active FROM currencies "
                + (activeOnly ? "WHERE active = 1 " : "")
                + "ORDER BY CASE code WHEN 'HUF' THEN 1 WHEN 'EUR' THEN 2 WHEN 'USD' THEN 3 ELSE 4 END, code";
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<CurrencyDef> list = new ArrayList<>();
            while (rs.next()) {
                list.add(mapCurrency(rs));
            }
            return list;
        } catch (SQLException e) {
            throw new DaoException("Failed to list currencies", e);
        }
    }

    public Optional<CurrencyDef> findCurrencyByCode(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT id, code, name_en, name_hu, symbol, decimal_places, active FROM currencies WHERE upper(code) = upper(?)";
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, code.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapCurrency(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DaoException("Failed to find currency: " + code, e);
        }
    }

    public int decimalPlacesFor(String currencyCode) {
        return findCurrencyByCode(currencyCode)
                .map(CurrencyDef::decimalPlaces)
                .orElseGet(() -> CurrencyDef.defaultDecimalsFor(currencyCode));
    }

    /**
     * Loads all configured currency decimal precisions in a single SQL query so callers rendering
     * multi-row tables or summaries never trigger N+1 lookups.
     */
    public Map<String, Integer> decimalPlacesMap() {
        String sql = "SELECT upper(code) AS code, decimal_places FROM currencies";
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            Map<String, Integer> map = new HashMap<>();
            while (rs.next()) {
                map.put(rs.getString("code"), rs.getInt("decimal_places"));
            }
            return map;
        } catch (SQLException e) {
            throw new DaoException("Failed to load currency decimal map", e);
        }
    }

    public long insertCurrency(String code, String nameEn, String nameHu, String symbol, int decimalPlaces) {
        String normCode = normalizeCurrencyCode(code);
        int dec = decimalPlaces <= 0 ? 0 : 2;
        String sql = """
                INSERT INTO currencies (code, name_en, name_hu, symbol, decimal_places, active)
                VALUES (?, ?, ?, ?, ?, 1)
                """;
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, normCode);
            ps.setString(2, nameEn.trim());
            ps.setString(3, nameHu.trim());
            ps.setString(4, symbol != null && !symbol.isBlank() ? symbol.trim() : normCode);
            ps.setInt(5, dec);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
                throw new SQLException("No key returned for currencies insert");
            }
        } catch (SQLException e) {
            throw new DaoException("Failed to insert currency: " + e.getMessage(), e);
        }
    }

    public void updateCurrency(long id, String code, String nameEn, String nameHu,
                               String symbol, int decimalPlaces, boolean active) {
        String normCode = normalizeCurrencyCode(code);
        int dec = decimalPlaces <= 0 ? 0 : 2;
        String sql = """
                UPDATE currencies
                SET code = ?, name_en = ?, name_hu = ?, symbol = ?, decimal_places = ?, active = ?
                WHERE id = ?
                """;
        db.executeInImmediateTransaction(conn -> {
            String savedCode = checkCodeChange(conn, CodeType.CURRENCY, id, normCode);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, savedCode);
                ps.setString(2, nameEn.trim());
                ps.setString(3, nameHu.trim());
                ps.setString(4, symbol != null && !symbol.isBlank() ? symbol.trim() : normCode);
                ps.setInt(5, dec);
                ps.setInt(6, active ? 1 : 0);
                ps.setLong(7, id);
                ps.executeUpdate();
            }
            return null;
        });
    }

    public boolean isCurrencyReferenced(String code) {
        return isReferenced(CodeType.CURRENCY, code);
    }

    public void deleteCurrency(long id) {
        deleteCode(CodeType.CURRENCY, id);
    }

    private boolean isReferenced(CodeType type, String code) {
        if (code == null || code.isBlank()) return false;
        try (Connection conn = db.getConnection()) {
            return isReferenced(conn, type, code);
        } catch (SQLException e) {
            throw new DaoException("Failed to check finance code references: " + code, e);
        }
    }

    private static boolean isReferenced(Connection conn, CodeType type, String code) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(type.references)) {
            ps.setString(1, code);
            if (type == CodeType.CURRENCY) {
                ps.setString(2, SettingsDao.PREFIX_COMPANY_IBAN + code.trim());
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Checks under the same writer reservation that will apply the change. */
    private static String checkCodeChange(Connection conn, CodeType type, long id, String replacement) throws SQLException {
        String current;
        try (PreparedStatement ps = conn.prepareStatement("SELECT code FROM " + type.table + " WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet row = ps.executeQuery()) {
                if (!row.next()) return replacement;
                current = row.getString(1);
            }
        }
        if (current.equalsIgnoreCase(replacement)) return current;
        if (isReferenced(conn, type, current)) throw new ReferencedCodeException(current);
        return replacement;
    }

    private void deleteCode(CodeType type, long id) {
        db.executeInImmediateTransaction(conn -> {
            checkCodeChange(conn, type, id, null);
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + type.table + " WHERE id = ?")) {
                ps.setLong(1, id);
                ps.executeUpdate();
            }
            return null;
        });
    }

    private static TaxType mapTaxType(ResultSet rs) throws SQLException {
        return new TaxType(
                rs.getLong("id"),
                rs.getString("code"),
                rs.getString("name_en"),
                rs.getString("name_hu"),
                BigDecimal.valueOf(rs.getDouble("rate_percent")).setScale(2, RoundingMode.HALF_UP),
                rs.getString("country_scope"),
                rs.getInt("active") == 1
        );
    }

    private static CurrencyDef mapCurrency(ResultSet rs) throws SQLException {
        return new CurrencyDef(
                rs.getLong("id"),
                rs.getString("code"),
                rs.getString("name_en"),
                rs.getString("name_hu"),
                rs.getString("symbol"),
                rs.getInt("decimal_places"),
                rs.getInt("active") == 1
        );
    }

    private static String normalizeCode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Code is required.");
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (!norm.matches("[A-Z0-9_-]{2,16}")) {
            throw new IllegalArgumentException("Code must be 2-16 uppercase letters, digits, '-' or '_'.");
        }
        return norm;
    }

    private static String normalizeCurrencyCode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Currency code is required.");
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (!norm.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Currency code must be a 3-letter ISO code (e.g. EUR, HUF, USD, GBP).");
        }
        return norm;
    }

    private static String normalizeScope(String raw) {
        if (raw == null || raw.isBlank()) {
            return "ANY";
        }
        String s = raw.trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "HU", "EU", "NON_EU", "ANY" -> s;
            default -> "ANY";
        };
    }
}
