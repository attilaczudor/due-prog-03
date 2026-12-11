package hu.due.rewear.dao;

import hu.due.rewear.TestWorkspaces;
import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.TimestampUpgradeReport;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.NavSettings;
import hu.due.rewear.model.PackageFilter;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.nav.NavCredentials;
import hu.due.rewear.service.SyncService;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One way of writing a moment down, held to by the database itself.
 *
 * <p>Two conventions were in use until this pass: the sorting module stored UTC instants and everything else
 * stored local date-times. Nothing enforced either, which is why a seeder once wrote local times into instant
 * columns and every sorting screen threw. A guard test is the only thing that stops that happening again,
 * because the wrong format is not a compile error and usually not even a visible one — until the night a
 * record lands on the wrong day.
 *
 * <p>These read the database rather than the code: whatever wrote a value, and whatever route it took to get
 * there, it is in the one format or it is not.
 */
class TimestampConventionTest {

    /** A business date: a day, with no clock on it at all. */
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /** Anything that looks like a date with a time after it, however it is punctuated. */
    private static final Pattern LOOKS_LIKE_A_MOMENT =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}.*");

    @TempDir
    Path tempDir;

    private AppContext ctx;

    @BeforeEach
    void setUp() {
        BusinessClock.useForTesting(Clock.fixed(
                LocalDate.of(2026, 11, 26).atTime(15, 30).atZone(BusinessClock.ZONE).toInstant(),
                BusinessClock.ZONE));
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(tempDir.resolve("moments.db")),
                new AppPreferences(tempDir.resolve("moments.properties")), i18n);
    }

    @AfterEach
    void tearDown() {
        BusinessClock.resetForTesting();
    }

    private record Column(String table, String name) {
        @Override
        public String toString() {
            return table + "." + name;
        }
    }

    private List<Column> columns(Connection conn) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'"
                     + " AND name NOT LIKE 'sqlite_%' ORDER BY name")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        List<Column> columns = new ArrayList<>();
        for (String table : tables) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
                while (rs.next()) {
                    columns.add(new Column(table, rs.getString("name")));
                }
            }
        }
        return columns;
    }

    private List<String> valuesOf(Connection conn, Column column) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT \"" + column.name() + "\" FROM \"" + column.table()
                     + "\" WHERE \"" + column.name() + "\" IS NOT NULL")) {
            while (rs.next()) {
                String value = rs.getString(1);
                if (value != null && !value.isBlank()) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    // ------------------------------------------------------- what the database holds

    @Test
    void everyStoredMomentIsAUtcInstantOfWholeSeconds() throws SQLException {
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        try (Connection conn = ctx.getDatabaseManager().getConnection()) {
            for (Column column : columns(conn)) {
                if (!column.name().endsWith("_at")) {
                    continue;
                }
                for (String value : valuesOf(conn, column)) {
                    checked++;
                    if (!DaoDateUtil.isCanonicalMoment(value)) {
                        offenders.add(column + " = " + value);
                    }
                }
            }
        }
        assertTrue(checked > 100, "Expected the demo workspace to be full of moments, found " + checked);
        assertTrue(offenders.isEmpty(),
                "A moment must be written as a UTC instant of whole seconds (2026-11-26T07:12:00Z):\n"
                        + String.join("\n", offenders.subList(0, Math.min(20, offenders.size()))));
    }

    @Test
    void nothingOutsideAnAtColumnHoldsAMoment() throws SQLException {
        List<String> offenders = new ArrayList<>();
        try (Connection conn = ctx.getDatabaseManager().getConnection()) {
            for (Column column : columns(conn)) {
                if (column.name().endsWith("_at")) {
                    continue;
                }
                for (String value : valuesOf(conn, column)) {
                    if (LOOKS_LIKE_A_MOMENT.matcher(value).matches()) {
                        offenders.add(column + " = " + value);
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(),
                "A column holding a moment must say so in its name, by ending in _at:\n"
                        + String.join("\n", offenders.subList(0, Math.min(20, offenders.size()))));
    }

    @Test
    void aBusinessDateIsADayAndNothingElse() throws SQLException {
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        try (Connection conn = ctx.getDatabaseManager().getConnection()) {
            for (Column column : columns(conn)) {
                String name = column.name();
                boolean businessDate = name.endsWith("_day") || name.endsWith("_date")
                        || name.endsWith("_on") || name.endsWith("_from") || name.endsWith("_until");
                if (!businessDate) {
                    continue;
                }
                for (String value : valuesOf(conn, column)) {
                    checked++;
                    if (!DATE.matcher(value).matches()) {
                        offenders.add(column + " = " + value);
                    }
                }
            }
        }
        assertTrue(checked > 20, "Expected the demo workspace to hold business dates, found " + checked);
        assertTrue(offenders.isEmpty(),
                "A business date is the day the work belongs to, with no clock on it:\n"
                        + String.join("\n", offenders));
    }

    // ------------------------------------------------------------ reading and writing

    @Test
    void aMomentSurvivesBeingWrittenAndReadBack() {
        LocalDateTime midnightThirty = LocalDateTime.of(2026, 11, 25, 0, 30);

        String stored = DaoDateUtil.format(midnightThirty);

        assertEquals("2026-11-24T23:30:00Z", stored,
                "Half past midnight in Budapest in November is half past eleven the evening before, in UTC");
        assertEquals(midnightThirty, DaoDateUtil.parse(stored), "And it reads back as the time it was");
    }

    @Test
    void theOffsetIsTheOneThatWasInForceThatDay() {
        // Summer time: Budapest is two hours ahead of UTC in July and one in November. A fixed offset — or
        // SQLite, which has no time zone database at all — would put one of these an hour out.
        assertEquals("2026-07-15T10:00:00Z", DaoDateUtil.format(LocalDateTime.of(2026, 7, 15, 12, 0)));
        assertEquals("2026-11-15T11:00:00Z", DaoDateUtil.format(LocalDateTime.of(2026, 11, 15, 12, 0)));
    }

    @Test
    void aMomentWrittenBeforeThisConventionIsReadAsTheBudapestTimeItMeant() {
        Instant legacy = DaoDateUtil.parseInstant("2026-11-25 00:30:00");

        assertEquals(Instant.parse("2026-11-24T23:30:00Z"), legacy,
                "A local date-time written before the convention meant Budapest, the only clock there was");
        assertEquals(legacy, DaoDateUtil.parseInstant("2026-11-24T23:30:00Z"),
                "Both ways of writing it name the same moment");
    }

    @Test
    void aMomentIsAlwaysTwentyCharactersSoThatTextComparisonsHold() {
        String withFraction = DaoDateUtil.format(Instant.parse("2026-11-26T07:12:00.123456Z"));

        assertEquals("2026-11-26T07:12:00Z", withFraction);
        assertEquals(20, withFraction.length());
        assertEquals(Instant.parse("2026-11-26T07:12:00Z"),
                DaoDateUtil.parseInstant("2026-11-26T07:12:00.123456Z"),
                "And reading one back drops the fraction too, so a value and its re-reading are equal");
        // Without truncation this is the trap: a fraction sorts before the same second without one, so
        // "the first moment of the shift" would quietly include the second before it.
        assertTrue("2026-11-26T07:12:00.123Z".compareTo("2026-11-26T07:12:00Z") < 0);
    }

    @Test
    void aLocalDayIsAskedForAsARangeOfMoments() {
        String[] day = DaoDateUtil.dayRange(LocalDate.of(2026, 11, 26));

        assertEquals("2026-11-25T23:00:00Z", day[0], "The Budapest day starts an hour before UTC's does");
        assertEquals("2026-11-26T23:00:00Z", day[1]);
        assertNotEquals(day[0].substring(0, 10), "2026-11-26",
                "Which is exactly why a day is not the first ten characters of a moment");
    }

    @Test
    void theEveningsIntakeIsCountedOnTheDayItHappened() {
        // Half past eleven at night in Budapest is already tomorrow in UTC. Counting by the first ten
        // characters of the stored moment would put this package on the 27th.
        BusinessClock.useForTesting(Clock.fixed(
                LocalDate.of(2026, 11, 26).atTime(23, 30).atZone(BusinessClock.ZONE).toInstant(),
                BusinessClock.ZONE));
        AppContext evening = new AppContext(new DatabaseManager(tempDir.resolve("evening.db")),
                new AppPreferences(tempDir.resolve("evening.properties")), I18nManager.getInstance());
        TestWorkspaces.clearSeededSortingHistory(evening);
        int before = evening.getPackageDao().countCreatedOnDate(LocalDate.of(2026, 11, 26));

        var operator = evening.getUserDao().findByUsername("operator").orElseThrow();
        evening.getSession().login(operator);
        var dict = evening.getDictionaryDao();
        evening.getInventoryService().createPackages(
                dict.findTargetGroups(true).get(0), dict.findGarmentTypes(true).get(0),
                dict.findQualityGrades(true).get(0), dict.findPackageTypes(true).get(0),
                evening.getLocationDao().findByType(hu.due.rewear.model.LocationType.OPERATOR_STATION, true).get(0),
                new java.math.BigDecimal("12"), 1, null, null, operator.id());

        assertEquals(before + 1, evening.getPackageDao().countCreatedOnDate(LocalDate.of(2026, 11, 26)),
                "A package made at half past eleven belongs to the day the operator was working");
        assertEquals(0, evening.getPackageDao().countCreatedOnDate(LocalDate.of(2026, 11, 27)),
                "And not to the day UTC had already reached");
    }

    @Test
    void theNightShiftsWaitForMaterialIsCountedOnTheDayItHappened() {
        // Half past midnight in Budapest is still the previous day in UTC. Asking for the day by comparing
        // dates would leave the night shift's waiting out of its own day's figures.
        BusinessClock.useForTesting(Clock.fixed(
                LocalDate.of(2026, 11, 26).atTime(0, 30).atZone(BusinessClock.ZONE).toInstant(),
                BusinessClock.ZONE));
        AppContext night = new AppContext(new DatabaseManager(tempDir.resolve("night.db")),
                new AppPreferences(tempDir.resolve("night.properties")), I18nManager.getInstance());
        TestWorkspaces.clearSeededSortingHistory(night);

        var manager = night.getUserDao().findByUsername("manager").orElseThrow();
        var sorter = night.getUserDao().findByUsername("sorter01").orElseThrow();
        var driver = night.getUserDao().findByUsername("forklift").orElseThrow();
        night.getSession().login(manager);
        var sorting = night.getSortingService();
        long lot = sorting.receive("RAW-NIGHT", "Vegyes", "Dunaújváros", new java.math.BigDecimal("900"));
        sorting.storeLot(lot, night.getLocationDao()
                .findByType(hu.due.rewear.model.LocationType.STORAGE, true).get(0).id());
        night.getSession().login(sorter);
        long request = sorting.requestSupply(lot);

        BusinessClock.useForTesting(Clock.fixed(
                LocalDate.of(2026, 11, 26).atTime(0, 55).atZone(BusinessClock.ZONE).toInstant(),
                BusinessClock.ZONE));
        night.getSession().login(driver);
        sorting.deliver(request, new java.math.BigDecimal("200"));

        night.getSession().login(manager);
        var report = night.getDowntimeService()
                .report(new DowntimeDao.Scope(LocalDate.of(2026, 11, 26), LocalDate.of(2026, 11, 26), null, null));

        assertEquals(25, report.waitingForStockMinutes(),
                "The sorter waited twenty-five minutes on the 26th, whatever date UTC was on");
    }

    // ------------------------------------------------------------------ the migration

    @Test
    void anOlderDatabaseIsBroughtIntoTheOneFormatWithoutChangingAnyMoment() throws SQLException {
        executeSql(
                "DELETE FROM app_settings WHERE setting_key = 'schema.timestamps.utc.v1'",
                "UPDATE notifications SET created_at = '2026-11-25 00:30:00'",
                "UPDATE chat_messages SET created_at = '2026-11-25T10:20:30.456Z'",
                "UPDATE users SET created_at = '2026-10-25T02:30:00+01:00'");

        var report = reopen().getTimestampUpgrade();

        assertFalse(report.alreadyCurrent());
        assertFalse(report.needsReview());
        assertTrue(report.converted() > 0);
        assertEquals("2026-11-24T23:30:00Z", readValue("SELECT created_at FROM notifications"));
        assertEquals("2026-11-25T10:20:30Z", readValue("SELECT created_at FROM chat_messages"));
        assertEquals("2026-10-25T01:30:00Z", readValue("SELECT created_at FROM users"));
    }

    @Test
    void startupRetainsDamagedTimestampsAndStillConvertsValidHistory() throws SQLException {
        executeSql(
                "DELETE FROM app_settings WHERE setting_key = 'schema.timestamps.utc.v1'",
                "CREATE TABLE old_timestamp_fixture (id INTEGER PRIMARY KEY, created_at TEXT)",
                """
                INSERT INTO old_timestamp_fixture VALUES
                (1, '2026-02-31 07:15:00'), (2, '2026-02-31T07:15:00Z'), (3, 'unreadable'),
                (4, '2026-10-25 02:30:00'), (5, '2026-03-29 02:30:00'), (6, '   '),
                (7, NULL), (8, '2026-11-25 00:30:00')
                """,
                "UPDATE devices SET last_seen_at = 'device history needs attention'");

        var report = reopen().getTimestampUpgrade();

        assertFalse(report.alreadyCurrent());
        assertTrue(report.needsReview());
        assertEquals(7, report.invalidCount());
        assertEquals(1, report.converted());
        assertTrue(report.locations().contains(new TimestampUpgradeReport.Cell("old_timestamp_fixture", "created_at", 1)));
        assertTrue(report.locations().contains(new TimestampUpgradeReport.Cell("devices", "last_seen_at", 1)));
        String notice = report.notice(I18nManager.getInstance());
        assertTrue(notice.contains("old_timestamp_fixture.created_at"));
        assertFalse(notice.contains("unreadable"));
        assertEquals("2026-02-31 07:15:00", readValue("SELECT created_at FROM old_timestamp_fixture WHERE id = 1"));
        assertEquals("2026-02-31T07:15:00Z", readValue("SELECT created_at FROM old_timestamp_fixture WHERE id = 2"));
        assertEquals("unreadable", readValue("SELECT created_at FROM old_timestamp_fixture WHERE id = 3"));
        assertEquals("2026-10-25 02:30:00", readValue("SELECT created_at FROM old_timestamp_fixture WHERE id = 4"));
        assertEquals("2026-03-29 02:30:00", readValue("SELECT created_at FROM old_timestamp_fixture WHERE id = 5"));
        assertEquals("   ", readValue("SELECT created_at FROM old_timestamp_fixture WHERE id = 6"));
        assertNull(readValue("SELECT created_at FROM old_timestamp_fixture WHERE id = 7"));
        assertEquals("2026-11-24T23:30:00Z", readValue("SELECT created_at FROM old_timestamp_fixture WHERE id = 8"));
        assertEquals("device history needs attention", readValue("SELECT last_seen_at FROM devices WHERE id = 1"));

        // The maintainer repairs these fixture records using verified values from the original documents.
        executeSql(
                "UPDATE old_timestamp_fixture SET created_at = '2026-02-28T06:15:00Z' WHERE id <= 6",
                "UPDATE devices SET last_seen_at = '2026-11-24T23:30:00Z'");
        var repaired = reopen().getTimestampUpgrade();
        assertFalse(repaired.alreadyCurrent(), "A database with unresolved values must be tried again");
        assertFalse(repaired.needsReview());
        assertTrue(reopen().getTimestampUpgrade().alreadyCurrent());
    }

    @Test
    void olderSortingRosterUsesKnownHelperWhenPackTimeIsDamaged() throws SQLException {
        executeSql(
                "DELETE FROM app_settings WHERE setting_key = 'schema.timestamps.utc.v1'",
                "ALTER TABLE sorting_teams ADD COLUMN helper_id INTEGER REFERENCES users(id)",
                "ALTER TABLE sorting_requests ADD COLUMN helper_id INTEGER REFERENCES users(id)",
                """
                UPDATE sorting_requests SET helper_id = (SELECT id FROM users WHERE username = 'helper01')
                WHERE id = (SELECT request_id FROM sorting_bags WHERE packed_at IS NOT NULL ORDER BY id LIMIT 1)
                """,
                """
                UPDATE sorting_bags SET packed_at = 'unreadable', packed_by = NULL, pack_day = NULL
                WHERE id = (SELECT id FROM sorting_bags WHERE packed_at IS NOT NULL ORDER BY id LIMIT 1)
                """);
        String expectedPacker = readValue("SELECT id FROM users WHERE username = 'helper01'");

        var report = reopen().getTimestampUpgrade();

        assertEquals(1, report.invalidCount());
        assertEquals(expectedPacker, readValue("SELECT packed_by FROM sorting_bags WHERE packed_at = 'unreadable'"));
        assertNull(readValue("SELECT pack_day FROM sorting_bags WHERE packed_at = 'unreadable'"));
    }

    @Test
    void convertingADatabaseThatIsAlreadyConvertedChangesNothing() throws SQLException {
        assertFalse(ctx.getTimestampUpgrade().alreadyCurrent(), "Fresh installs record completion the first time");
        List<String> before = allMoments();

        var report = reopen().getTimestampUpgrade();

        assertTrue(report.alreadyCurrent());
        assertEquals(0, report.converted());
        assertEquals(before, allMoments());
        assertTrue(before.size() > 100);
    }

    @Test
    void aNullMomentStaysNull() throws SQLException {
        executeSql(
                "DELETE FROM app_settings WHERE setting_key = 'schema.timestamps.utc.v1'",
                "UPDATE sorting_requests SET finished_at = NULL, processed_grams = NULL, work_day = NULL");

        assertFalse(reopen().getTimestampUpgrade().needsReview());

        assertEquals("0", readValue("SELECT COUNT(*) FROM sorting_requests WHERE finished_at IS NOT NULL"));
        assertNull(DaoDateUtil.format((Instant) null));
        assertNull(DaoDateUtil.parse(null));
        assertNull(DaoDateUtil.parse("  "));
    }

    @Test
    void payrollNavStocktakeAndSyncWritersFollowTimestampConventions() throws Exception {
        var superAdmin = ctx.getUserDao().findByUsername("superadmin").orElseThrow();
        ctx.getSession().login(superAdmin);

        // Payroll tables
        var payroll = ctx.getPayrollService();
        payroll.initializeDepartments();
        var workspace = payroll.workspace(BusinessClock.today());
        long workerId = workspace.workers().get(0).id();
        long departmentId = workspace.departments().get(0).id();
        payroll.saveMonthlyGross(workerId, BusinessClock.today(), 400_000L);
        payroll.saveRate(departmentId, RoleCode.SORTER, BusinessClock.today(), 20_000L, new BigDecimal("10"));
        payroll.saveShift(0, workerId, BusinessClock.today(), departmentId, RoleCode.SORTER,
                new BigDecimal("100"), true);

        // NAV reporting tables (queue + event log on issued outgoing invoice)
        Map<NavSettings.Field, String> navFields = new EnumMap<>(NavSettings.Field.class);
        navFields.put(NavSettings.Field.ENABLED, "true");
        navFields.put(NavSettings.Field.ENVIRONMENT, "TEST");
        navFields.put(NavSettings.Field.TAX_NUMBER, "27891042");
        navFields.put(NavSettings.Field.VAT_CODE, "2");
        navFields.put(NavSettings.Field.COUNTY_CODE, "07");
        navFields.put(NavSettings.Field.LOGIN, "tech-user-1");
        ctx.getSettingsDao().saveNavSettings(new NavSettings(navFields));
        ctx.getNavCredentialStore().save(new NavCredentials("Technical-Pass-2026",
                "sign-key-abcdefghijklmno", "0123456789abcdef"));
        ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null,
                "NAV Buyer", "12345678-2-42", "Budapest", "buyer@example.com",
                "Sorted textiles", new BigDecimal("5"), "kg", new BigDecimal("10.00"),
                new BigDecimal("27"), BusinessClock.today(), BusinessClock.today().plusDays(14),
                InvoiceStatus.ISSUED, superAdmin.id());

        // Stocktake sessions & counts
        var inStock = ctx.getPackageDao().findByFilter(
                new PackageFilter(null, PackageStatus.IN_STOCK, null, null, null, null, null)).get(0);
        var stocktakeSession = ctx.getStocktakeService().open(null, null, "timestamp check");
        ctx.getStocktakeService().count(stocktakeSession.id(), inStock.qrCode(), inStock.weightKg(), false, "verified");
        ctx.getStocktakeService().close(stocktakeSession.id());

        // Sync state & sync conflicts
        long peerId;
        try (Connection conn = ctx.getDatabaseManager().getConnection();
             var ps = conn.prepareStatement(
                     "INSERT INTO devices(name, kind, registered_at) VALUES ('HANDHELD-01', 'HANDHELD', ?) RETURNING id")) {
            ps.setString(1, DaoDateUtil.format(BusinessClock.now()));
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                peerId = rs.getLong(1);
            }
        }
        ctx.getSyncService().recordSync(peerId, ctx.getChangeLogDao().latestSequence(), 0);
        var relocTarget = ctx.getLocationDao().findByType(hu.due.rewear.model.LocationType.STORAGE, true).stream()
                .filter(loc -> loc.id() != inStock.locationId())
                .findFirst()
                .orElse(ctx.getLocationDao().findAll(true).get(0));
        ctx.getSession().login(ctx.getUserDao().findByUsername("manager").orElseThrow());
        ctx.getInventoryService().relocatePackage(inStock.id(), relocTarget.id(), "timestamp sync check", superAdmin.id());
        ctx.getSession().login(superAdmin);
        ctx.getSyncService().classify(peerId, List.of(new SyncService.IncomingChange(
                "inventory_packages", inStock.id(), ChangeLogDao.Operation.UPDATE,
                1L, "HANDHELD-01", "Peer Operator")));

        Map<String, Integer> checkedByTable = new LinkedHashMap<>();
        List<String> offenders = new ArrayList<>();
        try (Connection conn = ctx.getDatabaseManager().getConnection()) {
            for (Column column : columns(conn)) {
                String name = column.name();
                boolean moment = name.endsWith("_at");
                boolean businessDate = name.endsWith("_day") || name.endsWith("_date")
                        || name.endsWith("_on") || name.endsWith("_from") || name.endsWith("_until");
                for (String value : valuesOf(conn, column)) {
                    checkedByTable.merge(column.table(), 1, Integer::sum);
                    if (moment && !DaoDateUtil.isCanonicalMoment(value)) {
                        offenders.add(column + " = " + value);
                    } else if (!moment && LOOKS_LIKE_A_MOMENT.matcher(value).matches()) {
                        offenders.add(column + " = " + value);
                    } else if (businessDate && !DATE.matcher(value).matches()) {
                        offenders.add(column + " = " + value);
                    }
                }
            }
        }
        assertEquals(List.of(), offenders, "Non-canonical timestamps or business dates:\n" + String.join("\n", offenders));
        for (String table : List.of(
                "payroll_shifts", "payroll_department_rates", "payroll_worker_base",
                "nav_invoice_reports", "nav_report_events",
                "stocktake_sessions", "stocktake_counts",
                "device_sync_state", "sync_conflicts")) {
            assertTrue(checkedByTable.getOrDefault(table, 0) > 0,
                    "Expected populated timestamp/date coverage for " + table);
        }
    }

    @Test
    void noSourceOrSchemaQueriesATimestampColumnByDatePrefix() throws Exception {
        Pattern prefixLike = Pattern.compile("(?i)\\b\\w+_at\\s+(?:LIKE|GLOB)\\b");
        Pattern prefixFunc = Pattern.compile("(?i)\\b(?:substr|date)\\s*\\(\\s*(?:\\w+\\.)?\\w+_at\\b");
        List<String> offenders = new ArrayList<>();

        List<Path> files = new ArrayList<>();
        try (var walk = Files.walk(Path.of("src/main/java/hu/due/rewear"))) {
            files.addAll(walk.filter(p -> p.toString().endsWith(".java")).sorted().toList());
        }
        files.add(Path.of("src/main/resources/db/schema.sql"));

        for (Path file : files) {
            List<String> lines = Files.readAllLines(file);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).strip();
                if (line.startsWith("//") || line.startsWith("*") || line.startsWith("--")) {
                    continue;
                }
                if (prefixLike.matcher(line).find() || prefixFunc.matcher(line).find()) {
                    offenders.add(file.getFileName() + ":" + (i + 1) + "  " + line);
                }
            }
        }
        assertEquals(List.of(), offenders,
                "Query local days with DaoDateUtil.dayRange, never text-prefix matching on _at columns:\n  "
                        + String.join("\n  ", offenders));
    }

    private AppContext reopen() {
        return new AppContext(new DatabaseManager(tempDir.resolve("moments.db")),
                new AppPreferences(tempDir.resolve("moments.properties")), I18nManager.getInstance());
    }

    private void executeSql(String... statements) throws SQLException {
        try (var conn = ctx.getDatabaseManager().getConnection(); var stmt = conn.createStatement()) {
            for (String sql : statements) {
                stmt.executeUpdate(sql);
            }
        }
    }

    private String readValue(String sql) throws SQLException {
        try (var conn = ctx.getDatabaseManager().getConnection();
             var stmt = conn.createStatement();
             var rows = stmt.executeQuery(sql)) {
            assertTrue(rows.next(), "Expected an existing record");
            return rows.getString(1);
        }
    }

    private List<String> allMoments() throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection conn = ctx.getDatabaseManager().getConnection()) {
            for (Column column : columns(conn)) {
                if (column.name().endsWith("_at")) {
                    values.addAll(valuesOf(conn, column));
                }
            }
        }
        return values;
    }
}
