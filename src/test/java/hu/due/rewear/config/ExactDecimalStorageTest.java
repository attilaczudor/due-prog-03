package hu.due.rewear.config;

import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Money and mass are kept as exact decimals, not as binary floating point numbers, so a value comes back
 * exactly as it was written and a column of them adds up exactly. Mass counts because the
 * extended-producer-responsibility fee is charged per kilogram placed on the market, which makes a recorded
 * weight a financial control rather than merely a measurement.
 */
class ExactDecimalStorageTest {

    @TempDir
    Path tempDir;

    private AppContext openApp(String name) {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        return new AppContext(new DatabaseManager(tempDir.resolve(name)),
                new AppPreferences(tempDir.resolve(name + ".properties")), i18n);
    }

    /** Every column that must be exact decimal text, derived from schema metadata plus verified against all tables. */
    private static List<String> notStoredAsText(Connection conn) throws SQLException {
        List<String> wrong = new ArrayList<>();
        List<String> tables = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        int checkedExactColumns = 0;
        for (String table : tables) {
            try (Statement st = conn.createStatement();
                 ResultSet cols = st.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
                while (cols.next()) {
                    String column = cols.getString("name");
                    String declared = cols.getString("type").toUpperCase(java.util.Locale.ROOT);
                    boolean isMoneyOrMass = column.endsWith("_kg") || column.endsWith("_amount")
                            || column.endsWith("_price") || column.endsWith("_total")
                            || column.endsWith("_net") || column.endsWith("_balance")
                            || column.equals("price_per_kg") || column.equals("unit_price") || column.equals("exchange_rate")
                            || column.equals("quantity") && table.equals("invoice_items")
                            || column.equals("amount") && table.equals("bank_transactions");
                    boolean isGramsOrMinutes = column.endsWith("_grams") || column.endsWith("_minutes")
                            || column.endsWith("_huf");
                    if (isMoneyOrMass) {
                        checkedExactColumns++;
                        if (!"TEXT".equals(declared)) {
                            wrong.add(table + "." + column + "(declared:" + declared + ")");
                        }
                        try (Statement check = conn.createStatement();
                             ResultSet types = check.executeQuery(
                                     "SELECT DISTINCT typeof(\"" + column + "\") FROM \"" + table + "\" WHERE \"" + column + "\" IS NOT NULL")) {
                            while (types.next()) {
                                if (!"text".equals(types.getString(1))) {
                                    wrong.add(table + "." + column + "(" + types.getString(1) + ")");
                                }
                            }
                        }
                    } else if (isGramsOrMinutes) {
                        checkedExactColumns++;
                        if (!"INTEGER".equals(declared)) {
                            wrong.add(table + "." + column + "(declared:" + declared + ")");
                        }
                        try (Statement check = conn.createStatement();
                             ResultSet types = check.executeQuery(
                                     "SELECT DISTINCT typeof(\"" + column + "\") FROM \"" + table + "\" WHERE \"" + column + "\" IS NOT NULL")) {
                            while (types.next()) {
                                if (!"integer".equals(types.getString(1))) {
                                    wrong.add(table + "." + column + "(" + types.getString(1) + ")");
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue(checkedExactColumns >= 35, "Expected PRAGMA table_info to check all money, mass, gram and minute columns: " + checkedExactColumns);
        return wrong;
    }

    @Test
    void everyAmountTheApplicationWritesIsStoredAsText() throws SQLException {
        AppContext ctx = openApp("money.db");
        var user = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(user);
        long userId = user.id();

        // An amount with digits a double cannot hold exactly.
        var invoice = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Pontos Kft.", "11111111-2-07", "2400 Dunaújváros", "buyer@test.hu",
                "Odd amount", new BigDecimal("3"), "kg", new BigDecimal("0.07"),
                new BigDecimal("27"), "HU-27", "EUR", BusinessClock.today(),
                BusinessClock.today().plusDays(14), InvoiceStatus.ISSUED, userId);

        assertEquals(0, new BigDecimal("0.21").compareTo(invoice.netAmount()));
        var reloaded = ctx.getInvoiceDao().findById(invoice.id()).orElseThrow();
        assertEquals(invoice.netAmount(), reloaded.netAmount(), "An amount must survive the round trip exactly");
        assertEquals(0, new BigDecimal("0.06").compareTo(reloaded.vatAmount()));
        assertEquals(0, new BigDecimal("0.27").compareTo(reloaded.grossAmount()));

        try (Connection conn = ctx.getDatabaseManager().getConnection()) {
            assertEquals(List.of(), notStoredAsText(conn), "These columns are not text");
            // The exact digits are what is on disk, not a float that happens to print that way.
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT net_amount FROM invoices WHERE id=" + invoice.id())) {
                rs.next();
                assertEquals("0.21", rs.getString(1));
            }
        }
    }

    @Test
    void manySmallAmountsAddUpExactly() throws SQLException {
        AppContext ctx = openApp("sums.db");
        var user = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(user);
        long userId = user.id();
        List<InvoiceService_Line> lines = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            lines.add(new InvoiceService_Line("Line " + i, new BigDecimal("1"), "db", new BigDecimal("0.10")));
        }
        var invoice = ctx.getInvoiceService().createMultiLineManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Tized Kft.", "11111111-2-07", "2400 Dunaújváros", "buyer@test.hu",
                lines.stream().map(l -> new hu.due.rewear.service.InvoiceService.InvoiceLineInput(
                        l.description(), l.quantity(), l.unit(), l.unitPrice())).toList(),
                BigDecimal.ZERO, "EU-0", "EUR", BusinessClock.today(), BusinessClock.today().plusDays(14),
                InvoiceStatus.ISSUED, userId);

        // Ten times 0.10 is exactly 1.00; in binary floating point it is 0.9999999999999999.
        assertEquals(0, new BigDecimal("1.00").compareTo(invoice.netAmount()));
        BigDecimal summed = ctx.getInvoiceService().findItems(invoice.id()).stream()
                .map(item -> item.lineNet()).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, new BigDecimal("1.00").compareTo(summed));
    }

    @Test
    void anOlderDatabaseThatStoredMoneyAsFloatsIsConvertedWithoutLoss() throws SQLException {
        AppContext ctx = openApp("legacy-money.db");
        var db = ctx.getDatabaseManager();
        Map<Long, BigDecimal> grossBefore = new java.util.LinkedHashMap<>();
        for (var invoice : ctx.getInvoiceDao().findAll()) {
            grossBefore.put(invoice.id(), invoice.grossAmount());
        }
        assertTrue(grossBefore.size() > 1, "The demo should have invoices");

        // Put the invoice amounts back into a REAL column, the way an older database held them.
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = OFF");
            st.execute("CREATE TABLE invoices_backup AS SELECT * FROM invoices");
            st.execute("DROP TABLE invoices");
            st.execute("""
                    CREATE TABLE invoices (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        invoice_number TEXT NOT NULL UNIQUE,
                        direction TEXT NOT NULL,
                        category TEXT NOT NULL,
                        order_id INTEGER,
                        customer_id INTEGER,
                        partner_name TEXT NOT NULL,
                        partner_tax_number TEXT,
                        partner_address TEXT,
                        partner_email TEXT,
                        status TEXT NOT NULL DEFAULT 'ISSUED',
                        issue_date TEXT NOT NULL,
                        due_date TEXT NOT NULL,
                        paid_date TEXT,
                        net_amount REAL NOT NULL DEFAULT 0,
                        vat_rate REAL NOT NULL DEFAULT 27,
                        tax_type_code TEXT,
                        vat_amount REAL NOT NULL DEFAULT 0,
                        gross_amount REAL NOT NULL DEFAULT 0,
                        currency TEXT NOT NULL DEFAULT 'EUR',
                        exchange_rate REAL NOT NULL DEFAULT 400.0,
                        attachment_path TEXT,
                        archived_pdf_path TEXT,
                        credit_for_invoice_id INTEGER,
                        created_by INTEGER NOT NULL,
                        created_at TEXT NOT NULL
                    )
                    """);
            st.execute("INSERT INTO invoices SELECT id, invoice_number, direction, category, order_id,"
                    + " customer_id, partner_name, partner_tax_number, partner_address, partner_email, status,"
                    + " issue_date, due_date, paid_date, net_amount, vat_rate, tax_type_code, vat_amount,"
                    + " gross_amount, currency, exchange_rate, attachment_path, archived_pdf_path,"
                    + " credit_for_invoice_id, created_by, created_at FROM invoices_backup");
            st.execute("DROP TABLE invoices_backup");
            try (ResultSet rs = st.executeQuery("SELECT DISTINCT typeof(gross_amount) FROM invoices")) {
                rs.next();
                assertEquals("real", rs.getString(1), "Precondition: the amounts are floats again");
            }
        }

        // One row carries more precision than money ever should, as a division would leave behind.
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            st.execute("UPDATE invoices SET net_amount = 1.0/3 WHERE id = (SELECT MIN(id) FROM invoices)");
        }

        new SchemaInitializer(db).initialize();

        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            assertEquals(List.of(), notStoredAsText(conn), "Everything should be text after the upgrade");
            try (ResultSet rs = st.executeQuery(
                    "SELECT net_amount FROM invoices WHERE id = (SELECT MIN(id) FROM invoices)")) {
                rs.next();
                assertEquals("0.3333", rs.getString(1), "An amount is capped at four decimals, not left at fifteen");
            }
        }
        for (var invoice : ctx.getInvoiceDao().findAll()) {
            assertEquals(0, grossBefore.get(invoice.id()).compareTo(invoice.grossAmount()),
                    "Invoice " + invoice.invoiceNumber() + " changed value");
        }
        assertTrue(grossBefore.size() == ctx.getInvoiceDao().findAll().size(), "No invoice may be lost");
    }


    @Test
    void anExchangeRateKeepsItsDigitsWhenAnOlderDatabaseIsUpgraded() throws SQLException {
        AppContext ctx = openApp("legacy-rate.db");
        var db = ctx.getDatabaseManager();
        long first;
        long last;
        try (Connection conn = db.getConnection()) {
            putColumnBackToReal(conn, "invoices", "exchange_rate");
            try (Statement st = conn.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT MIN(id), MAX(id) FROM invoices")) {
                    rs.next();
                    first = rs.getLong(1);
                    last = rs.getLong(2);
                }
                st.execute("UPDATE invoices SET exchange_rate = 352.82 WHERE id = " + first);
                // A currency quoted per hundred units: 190.3712 forints for a hundred yen.
                st.execute("UPDATE invoices SET exchange_rate = 1.903712 WHERE id = " + last);
            }
        }

        new SchemaInitializer(db).initialize();

        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            assertEquals(List.of(), notStoredAsText(conn), "Everything should be text after the upgrade");
            try (ResultSet rs = st.executeQuery("SELECT exchange_rate FROM invoices WHERE id IN (" + first + ", "
                    + last + ") ORDER BY id")) {
                rs.next();
                assertEquals("352.82", rs.getString(1));
                rs.next();
                assertEquals("1.903712", rs.getString(1));
            }
        }
        assertEquals(new BigDecimal("352.82"), ctx.getInvoiceDao().findById(first).orElseThrow().exchangeRate());
        assertEquals(new BigDecimal("1.903712"), ctx.getInvoiceDao().findById(last).orElseThrow().exchangeRate());
    }

    /**
     * Rebuilds a table with one column's declared type changed, keeping its rows, the way an older database
     * held them. The definition is taken from the database itself so the test does not repeat the schema.
     */
    private static void putColumnBackToReal(Connection conn, String table, String column) throws SQLException {
        String create;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT sql FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
            rs.next();
            create = rs.getString(1);
        }
        String asText = column + " TEXT";
        assertTrue(create.contains(asText), column + " should be declared TEXT before the test changes it");
        String asReal = create.replace(asText, column + " REAL").replace("DEFAULT '0'", "DEFAULT 0");
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = OFF");
            st.execute("CREATE TABLE zz_backup AS SELECT * FROM " + table);
            // Dropped and recreated under the same name, never renamed: SQLite rewrites the child tables'
            // references to follow a rename, which would leave them pointing at a table that no longer exists.
            st.execute("DROP TABLE " + table);
            st.execute(asReal);
            st.execute("INSERT INTO " + table + " SELECT * FROM zz_backup");
            st.execute("DROP TABLE zz_backup");
        }
    }

    @Test
    void aWeightIsStoredWithTheDigitsItWasGiven() throws SQLException {
        AppContext ctx = openApp("mass.db");
        long userId = ctx.getUserDao().findByUsername("manager").orElseThrow().id();
        // Package weights are whole kilograms since pass 89, so the weight here is whole; it must still go in
        // and come back as exactly the text it was, never through a double.
        BigDecimal awkward = new BigDecimal("10");
        long packageId;
        try (Connection conn = ctx.getDatabaseManager().getConnection()) {
            packageId = ctx.getPackageDao().insert(conn, "EXACT-KG-1",
                    firstId(conn, "target_groups"), firstId(conn, "garment_types"),
                    firstId(conn, "quality_grades"), firstId(conn, "package_types"),
                    firstId(conn, "warehouse_locations"), awkward, "A1",
                    hu.due.rewear.model.PackageStatus.IN_STOCK, null, userId, BusinessClock.now());
        }

        assertEquals(awkward, ctx.getPackageDao().findById(packageId).orElseThrow().weightKg(),
                "A weight must survive the round trip exactly");
        try (Connection conn = ctx.getDatabaseManager().getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT typeof(weight_kg), weight_kg FROM inventory_packages WHERE id=" + packageId)) {
            rs.next();
            assertEquals("text", rs.getString(1));
            assertEquals("10", rs.getString(2), "The digits on disk are the digits that were weighed");
        }
    }

    @Test
    void anOlderDatabaseThatStoredWeightsAsFloatsIsConvertedWithoutLoss() throws SQLException {
        AppContext ctx = openApp("legacy-mass.db");
        var db = ctx.getDatabaseManager();
        Map<Long, BigDecimal> weightBefore = new java.util.LinkedHashMap<>();
        for (var pkg : ctx.getPackageDao().findByFilter(
                new hu.due.rewear.model.PackageFilter(null, null, null, null, null, null, null))) {
            weightBefore.put(pkg.id(), pkg.weightKg());
        }
        assertTrue(weightBefore.size() > 1, "The demo should have packages");

        try (Connection conn = db.getConnection()) {
            putColumnBackToReal(conn, "inventory_packages", "weight_kg");
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT DISTINCT typeof(weight_kg) FROM inventory_packages")) {
                rs.next();
                assertEquals("real", rs.getString(1), "Precondition: the weights are floats again");
            }
        }
        // One row carries the precision a scale reading never has, as an average or a conversion would leave.
        long overPrecise;
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            overPrecise = firstId(conn, "inventory_packages");
            st.execute("UPDATE inventory_packages SET weight_kg = 1.0/3 WHERE id = " + overPrecise);
        }

        new SchemaInitializer(db).initialize();

        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            assertEquals(List.of(), notStoredAsText(conn), "Everything should be text after the upgrade");
            try (ResultSet rs = st.executeQuery(
                    "SELECT weight_kg FROM inventory_packages WHERE id = " + overPrecise)) {
                rs.next();
                // Capped at four decimals by the exact-decimal conversion, then brought to whole kilograms,
                // at least one, by the whole-kilogram conversion that follows it.
                assertEquals("1", rs.getString(1), "A weight is not left at fifteen decimals");
            }
        }
        var after = ctx.getPackageDao().findByFilter(
                new hu.due.rewear.model.PackageFilter(null, null, null, null, null, null, null));
        assertEquals(weightBefore.size(), after.size(), "No package may be lost");
        for (var pkg : after) {
            if (pkg.id() != overPrecise) {
                assertEquals(0, weightBefore.get(pkg.id()).compareTo(pkg.weightKg()),
                        "Package " + pkg.qrCode() + " changed weight");
            }
        }
    }

    @Test
    void daoLayerDoesNotUseFloatingPointForMoneyOrMassColumns() throws Exception {
        // Explicit allow-list: REAL-declared rate columns and SQLite display-only aggregate footers.
        List<String> allowedMarkers = List.of(
                "vat_rate", "rate_percent", "ratePercent",
                "total_kg", "total_eur", "total_huf", "total_weight", "used_weight_kg",
                "vatRate.doubleValue()");
        List<String> offenders = new ArrayList<>();
        try (var walk = java.nio.file.Files.walk(Path.of("src/main/java/hu/due/rewear/dao"))) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                List<String> lines = java.nio.file.Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (line.startsWith("//") || line.startsWith("*")) {
                        continue;
                    }
                    if (line.contains("setDouble(") || line.contains("getDouble(")) {
                        boolean allowed = allowedMarkers.stream().anyMatch(line::contains);
                        if (!allowed) {
                            offenders.add(file.getFileName() + ":" + (i + 1) + "  " + line);
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), offenders,
                "DAO code must read and write exact money/mass columns via ExactDecimal, not getDouble/setDouble:\n  "
                        + String.join("\n  ", offenders));
    }

    private static long firstId(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT MIN(id) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** Local shape so the test reads clearly; mapped onto the service's own input type. */
    private record InvoiceService_Line(String description, BigDecimal quantity, String unit, BigDecimal unitPrice) { }
}
