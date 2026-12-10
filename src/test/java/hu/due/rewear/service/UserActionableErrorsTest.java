package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.User;
import hu.due.rewear.model.WarehouseLocation;
import hu.due.rewear.service.LocalPutawayExchange.Station;
import hu.due.rewear.ui.UiErrors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A failure the user can do something about says what it is (review finding R3). Each of these was a plain
 * exception with English text, which the screens show only as "Unexpected error".
 */
class UserActionableErrorsTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;
    private I18nManager i18n;
    private User manager;

    @BeforeEach
    void setUp() {
        i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("en");
        ctx = new AppContext(new DatabaseManager(tempDir.resolve("errors.db")),
                new AppPreferences(tempDir.resolve("errors.properties")), i18n);
        manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);
    }

    /** The failure carries {@code key}, and the screen shows that key's text rather than the generic one. */
    private <T extends Throwable> void refusedWith(Class<T> type, String key, Executable action) {
        T failure = assertThrows(type, action);
        assertInstanceOf(LocalizedError.class, failure, "Shown as \"Unexpected error\": " + failure.getMessage());
        assertEquals(key, ((LocalizedError) failure).messageKey());
        String shown = UiErrors.format(failure, i18n);
        assertNotEquals(i18n.t("common.unexpected_error"), shown);
        i18n.setLanguage("hu");
        try {
            assertNotEquals(i18n.t("common.unexpected_error"), UiErrors.format(failure, i18n));
            assertNotEquals(i18n.tForLanguage("en", key), i18n.tForLanguage("hu", key), key + " has its own Hungarian text");
        } finally {
            i18n.setLanguage("en");
        }
    }

    private WarehouseLocation station() {
        return ctx.getLocationDao().findByType(LocationType.OPERATOR_STATION, true).get(0);
    }

    private InventoryPackage newPackage() {
        var dict = ctx.getDictionaryDao();
        return ctx.getInventoryService().createPackages(
                dict.findTargetGroups(true).get(0), dict.findGarmentTypes(true).get(0),
                dict.findQualityGrades(true).get(0), dict.findPackageTypes(true).get(0),
                station(), new BigDecimal("20"), 1, null, null, manager.id()).get(0);
    }

    @Test
    void aScannedCodeNoPackageHasIsNamed() {
        var session = ctx.getStocktakeService().open(null, null, "Whole warehouse");
        refusedWith(IllegalArgumentException.class, "error.package.unknown_code", () ->
                ctx.getStocktakeService().count(session.id(), "2026-01-01-00-00-X-XXX-A-A-10-FF", null, false, null));
        var failure = assertThrows(IllegalArgumentException.class, () ->
                ctx.getStocktakeService().count(session.id(), "2026-01-01-00-00-X-XXX-A-A-10-FF", null, false, null));
        assertTrue(UiErrors.format(failure, i18n).contains("2026-01-01-00-00-X-XXX-A-A-10-FF"), "The code is named");
    }

    @Test
    void anUnknownWebshopProductCodeIsNamed() throws Exception {
        long customer = ctx.getCustomerDao().findAll(true).get(0).id();
        Path file = tempDir.resolve("order.properties");
        Files.writeString(file, """
                source=demo-webshop
                external_id=SHOP-404
                customer_id=%d
                currency=EUR
                product.1=B,NOPE,CR,B,10
                """.formatted(customer));
        refusedWith(IllegalArgumentException.class, "error.order.webshop_unknown_code", () ->
                WebshopOrderFile.importOrder(file, ctx.getDictionaryDao(), ctx.getOrderService(), manager.id()));
    }

    @Test
    void rawStockAndPutawayNeedTheRightKindOfLocation() {
        refusedWith(IllegalStateException.class, "error.sorting.storage_location_required", () ->
                ctx.getSortingService().storeLot(1L, station().id()));
        InventoryPackage pkg = newPackage();
        refusedWith(IllegalArgumentException.class, "error.transport.destination_required", () ->
                ctx.getTransportService().putawayToStorage(List.of(pkg.id()), station().id(), manager.id()));
    }

    @Test
    void allCodesForOneMinuteTakenIsExplained() {
        refusedWith(IllegalStateException.class, "error.intake.hex_exhausted", () ->
                new ProductCodeService().generateUniqueCode(LocalDateTime.of(2026, 12, 10, 9, 0),
                        "L", "TSH", "A", "A", new BigDecimal("20"), code -> true));
    }

    @Test
    void aStationExchangeExplainsWhatIsMissingOrWrong() {
        InventoryPackage pkg = newPackage();
        LocalPutawayExchange exchange = ctx.getLocalPutawayExchange();
        WarehouseLocation shelf = ctx.getLocationDao().findByType(LocationType.STORAGE, true).get(0);

        refusedWith(IllegalStateException.class, "error.putaway.not_enrolled", () ->
                exchange.putaway(pkg.qrCode(), shelf.code()));

        UUID site = UUID.randomUUID();
        Station here = new Station(site, UUID.randomUUID());
        exchange.enrol(here);
        refusedWith(IllegalArgumentException.class, "error.package.unknown_code", () ->
                exchange.putaway("2026-01-01-00-00-X-XXX-A-A-10-FF", shelf.code()));
        refusedWith(IllegalArgumentException.class, "error.putaway.shelf_required", () ->
                exchange.putaway(pkg.qrCode(), station().code()));
        refusedWith(IllegalArgumentException.class, "error.putaway.shelf_required", () ->
                exchange.putawaySelected(List.of(pkg.id()), station().id()));

        var move = exchange.putaway(pkg.qrCode(), shelf.code());
        assertEquals(PackageStatus.IN_STOCK, ctx.getPackageDao().findById(pkg.id()).orElseThrow().status());
        refusedWith(IllegalArgumentException.class, "error.putaway.wrong_origin", () ->
                exchange.receive(here.stationId(), move));

        PutawayTransfer transfer = ctx.getPutawayTransfer();
        refusedWith(IllegalArgumentException.class, "error.putaway.choose_other_station", () ->
                transfer.trust(transfer.stationCode()));
        refusedWith(IllegalArgumentException.class, "error.putaway.station_not_trusted", () ->
                transfer.exportTo(tempDir.resolve("moves.transfer"), UUID.randomUUID(), 0));
    }
}
