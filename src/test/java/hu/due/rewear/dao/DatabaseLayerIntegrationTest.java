package hu.due.rewear.dao;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.DemoDataSeeder;
import hu.due.rewear.config.SchemaInitializer;
import hu.due.rewear.fixtures.PackageQrFixture;
import hu.due.rewear.model.CategoryWeightStat;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.MovementType;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderItem;
import hu.due.rewear.model.PackageFilter;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
import hu.due.rewear.model.WarehouseLocation;
import hu.due.rewear.service.ProductCodeService;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mindrot.jbcrypt.BCrypt;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseLayerIntegrationTest {

    @TempDir
    Path tempDir;

    private DatabaseManager db;
    private UserDao userDao;
    private DictionaryDao dictionaryDao;
    private WarehouseLocationDao locationDao;
    private InventoryPackageDao packageDao;
    private StockMovementDao movementDao;
    private OrderDao orderDao;
    private OrderItemDao orderItemDao;

    @BeforeEach
    void setUp() {
        db = new DatabaseManager(tempDir.resolve("test-rewear.db"));
        new SchemaInitializer(db).initialize();
        new DemoDataSeeder(db).seedIfEmpty();

        userDao = new UserDao(db);
        dictionaryDao = new DictionaryDao(db);
        locationDao = new WarehouseLocationDao(db);
        packageDao = new InventoryPackageDao(db);
        movementDao = new StockMovementDao(db);
        orderDao = new OrderDao(db);
        orderItemDao = new OrderItemDao(db);
    }

    @Test
    void seederIsIdempotentAndHashesDemoPasswordsWithBcrypt() {
        int initialCount = packageDao.findByFilter(PackageFilter.empty()).size();
        assertTrue(initialCount >= 20);

        // Running seeder a second time must not duplicate records
        new DemoDataSeeder(db).seedIfEmpty();
        assertEquals(initialCount, packageDao.findByFilter(PackageFilter.empty()).size());

        User admin = userDao.findByUsername("admin").orElseThrow();
        assertEquals(RoleCode.ADMIN, admin.roleCode());
        assertTrue(BCrypt.checkpw("admin123", admin.passwordHash()));
        assertFalse(BCrypt.checkpw("wrongpass", admin.passwordHash()));
    }

    @Test
    void findsSeededShowcasePackageAndSupportsUserCreatedDictionaryElements() {
        Optional<InventoryPackage> showcase = packageDao.findByQrCode("2026-11-12-11-23-L-TSH-A-A-25-3F");
        assertTrue(showcase.isPresent());
        assertEquals("Ladies", showcase.get().targetGroupNameEn());
        assertEquals("Pólók", showcase.get().garmentTypeNameHu());

        // Create brand-new custom dictionary entries directly in DB and build a package from them
        long tgId = dictionaryDao.insertTargetGroup("SP", "Sportswear", "Sportruházat");
        long gtId = dictionaryDao.insertGarmentType("TRK", "Tracksuits", "Melegítők");
        long qgId = dictionaryDao.insertQualityGrade("EX", "Extra Vintage", "Extra Vintage", new BigDecimal("12.00"));
        long ptId = dictionaryDao.insertPackageType("S", "Sack", "Nagyméretű zsák", new BigDecimal("0.30"), new BigDecimal("40"));
        WarehouseLocation loc = locationDao.findAll(true).get(0);
        User operator = userDao.findByUsername("operator").orElseThrow();

        ProductCodeService codeService = new ProductCodeService();
        LocalDateTime ts = LocalDateTime.of(2026, 11, 20, 17, 15);
        String qr = codeService.buildCode(ts, "SP", "TRK", "EX", "S", new BigDecimal("22"), "E9");

        long newId = db.executeInTransaction(conn -> {
            long id = packageDao.insert(conn, qr, tgId, gtId, qgId, ptId, loc.id(),
                    new BigDecimal("22"), "E9", PackageStatus.IN_STOCK, "Custom code test", operator.id(), ts);
            movementDao.insert(conn, id, MovementType.INTAKE, null, loc.id(), operator.id(), "Custom intake", ts);
            return id;
        });

        InventoryPackage created = packageDao.findById(newId).orElseThrow();
        assertEquals("2026-11-20-17-15-SP-TRK-EX-S-22-E9", created.qrCode());
        assertEquals("Sportruházat", created.localizedTargetGroup("hu"));
        assertTrue(dictionaryDao.isTargetGroupReferenced(tgId));
        assertEquals(1, movementDao.findByPackageId(newId).size());
    }

    @Test
    void enforcesUniqueQrCodeAndForeignKeyConstraints() {
        WarehouseLocation loc = locationDao.findAll(true).get(0);
        User admin = userDao.findByUsername("admin").orElseThrow();
        long tgId = dictionaryDao.findTargetGroups(true).get(0).id();
        long gtId = dictionaryDao.findGarmentTypes(true).get(0).id();
        long qgId = dictionaryDao.findQualityGrades(true).get(0).id();
        long ptId = dictionaryDao.findPackageTypes(true).get(0).id();

        // Duplicate QR code fails
        assertThrows(DaoException.class, () -> db.runInTransaction(conn ->
                packageDao.insert(conn, "2026-11-12-11-23-L-TSH-A-A-25-3F",
                        tgId, gtId, qgId, ptId, loc.id(), BigDecimal.TEN, "3F",
                        PackageStatus.IN_STOCK, null, admin.id(), BusinessClock.now())
        ));

        // Invalid FK (non-existent location ID 99999) fails because PRAGMA foreign_keys = ON
        assertThrows(DaoException.class, () -> db.runInTransaction(conn ->
                packageDao.insert(conn, "2026-11-20-17-20-L-TSH-A-A-10-AA",
                        tgId, gtId, qgId, ptId, 99999L, BigDecimal.TEN, "AA",
                        PackageStatus.IN_STOCK, null, admin.id(), BusinessClock.now())
        ));
    }

    @Test
    void reopeningInstallsAnIndexThatFindsEligibleStockInAllocationOrder() throws Exception {
        try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("DROP INDEX IF EXISTS idx_packages_order_allocation");
        }

        new SchemaInitializer(db).initialize();

        try (var conn = db.getConnection(); var stmt = conn.createStatement(); var rows = stmt.executeQuery("""
                EXPLAIN QUERY PLAN
                SELECT p.id FROM inventory_packages p JOIN warehouse_locations w ON w.id=p.location_id
                WHERE p.status='IN_STOCK' AND w.location_type='STORAGE' AND w.active=1
                  AND p.target_group_id=1 AND p.garment_type_id=1 AND p.quality_grade_id=1 AND p.package_type_id=1
                ORDER BY p.created_at,p.id LIMIT 10
                """)) {
            var plan = new ArrayList<String>();
            while (rows.next()) plan.add(rows.getString("detail"));
            assertTrue(plan.stream().anyMatch(step -> step.contains("SEARCH")
                    && step.contains("idx_packages_order_allocation")), plan.toString());
            assertFalse(plan.stream().anyMatch(step -> step.contains("TEMP B-TREE")), plan.toString());
        }
    }

    @Test
    void insertingAnotherSpellingOfAPackageQrIsRejected() {
        var original = packageDao.findByQrCode("2026-11-12-11-23-L-TSH-A-A-25-3F").orElseThrow();
        assertThrows(DaoException.class,
                () -> PackageQrFixture.copyPackage(db, original.id(), original.qrCode().toLowerCase(Locale.ROOT)));
    }

    @Test
    void packageSearchTreatsPercentUnderscoreAndBackslashAsLiteralCharacters() {
        WarehouseLocation loc = locationDao.findAll(true).get(0);
        User admin = userDao.findByUsername("admin").orElseThrow();
        long tgId = dictionaryDao.findTargetGroups(true).get(0).id();
        long gtId = dictionaryDao.findGarmentTypes(true).get(0).id();
        long qgId = dictionaryDao.findQualityGrades(true).get(0).id();
        long ptId = dictionaryDao.findPackageTypes(true).get(0).id();
        LocalDateTime now = BusinessClock.now();

        long pctId = db.executeInTransaction(conn -> packageDao.insert(conn, "2026-12-10-08-00-L-TSH-A-A-10-A1",
                tgId, gtId, qgId, ptId, loc.id(), BigDecimal.TEN, "A1",
                PackageStatus.IN_STOCK, "100% cotton batch", admin.id(), now));
        long underscoreId = db.executeInTransaction(conn -> packageDao.insert(conn, "2026-12-10-08-01-L-TSH-A-A-10-A2",
                tgId, gtId, qgId, ptId, loc.id(), BigDecimal.TEN, "A2",
                PackageStatus.IN_STOCK, "rack A_B note", admin.id(), now));
        long slashId = db.executeInTransaction(conn -> packageDao.insert(conn, "2026-12-10-08-02-L-TSH-A-A-10-A3",
                tgId, gtId, qgId, ptId, loc.id(), BigDecimal.TEN, "A3",
                PackageStatus.IN_STOCK, "bin\\shelf tag", admin.id(), now));

        PackageFilter pctFilter = new PackageFilter("100%", null, null, null, null, null, null);
        List<InventoryPackage> pctMatches = packageDao.findByFilter(pctFilter);
        assertEquals(List.of(pctId), pctMatches.stream().map(InventoryPackage::id).toList());
        assertEquals(1L, packageDao.summarise(pctFilter).packages());

        PackageFilter singlePercent = new PackageFilter("%", null, null, null, null, null, null);
        assertEquals(List.of(pctId), packageDao.findByFilter(singlePercent).stream().map(InventoryPackage::id).toList());

        PackageFilter underscoreFilter = new PackageFilter("_", null, null, null, null, null, null);
        assertEquals(List.of(underscoreId),
                packageDao.findByFilter(underscoreFilter).stream().map(InventoryPackage::id).toList());

        PackageFilter slashFilter = new PackageFilter("bin\\shelf", null, null, null, null, null, null);
        assertEquals(List.of(slashId),
                packageDao.findByFilter(slashFilter).stream().map(InventoryPackage::id).toList());
    }

    @Test
    void yearlyNumberAllocationUsesUniqueIndexCoveringScan() throws Exception {
        try (var conn = db.getConnection()) {
            assertUsesCoveringIndex(conn, "SELECT order_number AS number FROM orders", "ORD-2026-", "orders");
            assertUsesCoveringIndex(conn, "SELECT invoice_number AS number FROM invoices", "INV-OUT-2026-", "invoices");
        }
    }

    private static void assertUsesCoveringIndex(java.sql.Connection conn, String query, String prefix, String table)
            throws Exception {
        try (var ps = YearlyNumber.prepareQuery(conn, query, prefix, true);
             var rows = ps.executeQuery()) {
            var plan = new ArrayList<String>();
            while (rows.next()) {
                plan.add(rows.getString("detail"));
            }
            assertTrue(plan.stream().anyMatch(step -> step.contains("SEARCH " + table + " USING COVERING INDEX")),
                    "Expected covering index search for " + table + ": " + plan);
            assertFalse(plan.stream().anyMatch(step -> step.contains("SCAN " + table)),
                    "Must not fall back to full table scan on " + table + ": " + plan);
        }
    }

    @Test
    void caseInsensitiveQrLookupsUseAnIndexAndRejectRenamesIntoACollision() throws Exception {
        var original = packageDao.findByQrCode("2026-11-12-11-23-L-TSH-A-A-25-3F").orElseThrow();
        String lower = original.qrCode().toLowerCase(Locale.ROOT);
        long otherId = PackageQrFixture.copyPackage(db, original.id(), "ANOTHER-PACKAGE");
        assertThrows(DaoException.class, () -> updateQr(otherId, lower));
        assertEquals("ANOTHER-PACKAGE", packageDao.findById(otherId).orElseThrow().qrCode());

        updateQr(original.id(), lower);
        long resolvedId = db.executeInTransaction(conn -> packageDao.findByQrCode(conn, original.qrCode()).orElseThrow().id());
        assertEquals(original.id(), resolvedId);
        assertEquals(lower, packageDao.findByQrCode(" " + original.qrCode() + " ").orElseThrow().qrCode());
        assertTrue(packageDao.existsByQrCode(original.qrCode()));

        try (var conn = db.getConnection(); var stmt = conn.createStatement(); var row = stmt.executeQuery("""
                EXPLAIN QUERY PLAN SELECT id FROM inventory_packages WHERE qr_code = 'FIXTURE' COLLATE NOCASE LIMIT 2
                """)) {
            assertTrue(row.next());
            assertTrue(row.getString("detail").contains("SEARCH")
                    && row.getString("detail").contains("idx_packages_qr_code_nocase"), row.getString("detail"));
        }
    }

    private void updateQr(long id, String qr) {
        db.runInTransaction(conn -> {
            try (var update = conn.prepareStatement("UPDATE inventory_packages SET qr_code=? WHERE id=?")) {
                update.setString(1, qr);
                update.setLong(2, id);
                update.executeUpdate();
            }
        });
    }

    @Test
    void computesLocationOccupancyOrderItemsAndAnalyticsStats() {
        List<WarehouseLocation> locations = locationDao.findAll(true);
        assertTrue(locations.stream().anyMatch(l -> l.usedWeightKg().compareTo(BigDecimal.ZERO) > 0));

        List<Order> openOrders = orderDao.findOpenOrders();
        assertEquals(2, openOrders.size());
        assertEquals(2, orderDao.countOpenOrders());

        Order packingOrder = openOrders.stream()
                .filter(o -> "ORD-2026-0002".equals(o.orderNumber()))
                .findFirst()
                .orElseThrow();
        List<OrderItem> items = orderItemDao.findByOrderId(packingOrder.id());
        assertEquals(3, items.size());

        List<CategoryWeightStat> byQuality = packageDao.sumInStockWeightByQualityGrade();
        assertFalse(byQuality.isEmpty());
        List<CategoryWeightStat> byGarment = packageDao.sumInStockWeightByGarmentType();
        assertFalse(byGarment.isEmpty());
    }
}
