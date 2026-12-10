package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.PackageType;
import hu.due.rewear.model.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A package weighs a whole number of kilograms, at least one (maintainer decision, 10 December 2026).
 *
 * <p>Before this rule the intake accepted a weight to the gram and the QR code accepted two decimals, so a
 * package of 12.345 kg was accepted, then failed to be registered with nothing but "Unexpected error".
 */
class WholeKilogramWeightTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;
    private User manager;

    @BeforeEach
    void setUp() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(tempDir.resolve("kg.db")),
                new AppPreferences(tempDir.resolve("kg.properties")), i18n);
        manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);
    }

    private List<InventoryPackage> intake(BigDecimal weightKg) {
        var dict = ctx.getDictionaryDao();
        return ctx.getInventoryService().createPackages(
                dict.findTargetGroups(true).get(0), dict.findGarmentTypes(true).get(0),
                dict.findQualityGrades(true).get(0), dict.findPackageTypes(true).get(0),
                ctx.getLocationDao().findByType(LocationType.OPERATOR_STATION, true).get(0),
                weightKg, 1, null, null, manager.id());
    }

    @Test
    void aWeightToTheGramIsRefusedInWordsInsteadOfFailingAtTheCode() {
        var refused = assertThrows(IllegalArgumentException.class, () -> intake(new BigDecimal("12.345")));
        assertEquals("error.inventory.weight_whole_kg", ((hu.due.rewear.i18n.LocalizedError) refused).messageKey());
        assertThrows(IllegalArgumentException.class, () -> intake(new BigDecimal("0.4")));
    }

    @Test
    void aWholeWeightIsStoredAndPrintedWithoutADecimalPoint() throws Exception {
        InventoryPackage pkg = intake(new BigDecimal("25.000")).get(0);
        assertTrue(pkg.qrCode().contains("-25-"), pkg.qrCode());
        try (Connection conn = ctx.getDatabaseManager().getConnection(); Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT weight_kg FROM inventory_packages WHERE id = " + pkg.id())) {
            rs.next();
            assertEquals("25", rs.getString(1));
        }
    }

    @Test
    void aSortedBagRoundsHalfUpToWholeKilogramsAndOneUnderHalfAKiloIsRefused() {
        assertEquals(new BigDecimal("23"), SortingService.packageKilograms(23_456));
        assertEquals(new BigDecimal("24"), SortingService.packageKilograms(23_500));
        assertEquals(new BigDecimal("1"), SortingService.packageKilograms(500));
        var refused = assertThrows(IllegalArgumentException.class, () -> SortingService.packageKilograms(499));
        assertEquals("error.sorting.bag_under_one_kg", ((hu.due.rewear.i18n.LocalizedError) refused).messageKey());
    }

    @Test
    void theDatabaseLayerRefusesAFractionalWeightThatSkippedTheServices() {
        var dict = ctx.getDictionaryDao();
        long location = ctx.getLocationDao().findByType(LocationType.OPERATOR_STATION, true).get(0).id();
        var failure = assertThrows(IllegalStateException.class, () -> ctx.getDatabaseManager().runInTransaction(conn ->
                ctx.getPackageDao().insert(conn, "2026-12-10-10-00-L-TSH-A-A-12.5-AA",
                        dict.findTargetGroups(true).get(0).id(), dict.findGarmentTypes(true).get(0).id(),
                        dict.findQualityGrades(true).get(0).id(), dict.findPackageTypes(true).get(0).id(), location,
                        new BigDecimal("12.5"), "AA", PackageStatus.IN_STOCK, null, manager.id(),
                        hu.due.rewear.util.BusinessClock.now())));
        assertTrue(failure.getMessage().contains("whole kilograms"), failure.getMessage());
    }

    @Test
    void commonWeightsAreWholeKilogramsSortedWithoutRepeats() {
        assertEquals(List.of(15, 20, 25), PackageType.parseCommonWeights("25, 15 20;20"));
        assertEquals(List.of(), PackageType.parseCommonWeights("  "));
        assertThrows(IllegalArgumentException.class, () -> PackageType.parseCommonWeights("12.5"));
        assertThrows(IllegalArgumentException.class, () -> PackageType.parseCommonWeights("0"));
        assertEquals("45,55", PackageType.formatCommonWeights(List.of(45, 55)));

        var dao = ctx.getDictionaryDao();
        long id = dao.insertPackageType("Z", "Jumbo sack", "Óriászsák", BigDecimal.ONE, new BigDecimal("80"), List.of(60, 70));
        PackageType saved = dao.findPackageTypes(false).stream().filter(p -> p.id() == id).findFirst().orElseThrow();
        assertEquals(List.of(60, 70), saved.commonWeightsKg());

        // The older update keeps the common weights a type already has.
        dao.updatePackageType(id, "Z", "Jumbo sack", "Óriászsák", BigDecimal.ONE, new BigDecimal("90"), true);
        assertEquals(List.of(60, 70), dao.findPackageTypes(false).stream().filter(p -> p.id() == id)
                .findFirst().orElseThrow().commonWeightsKg());
    }
}
