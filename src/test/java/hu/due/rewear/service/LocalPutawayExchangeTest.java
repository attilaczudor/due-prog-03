package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.WarehouseLocation;
import hu.due.rewear.service.LocalPutawayExchange.Move;
import hu.due.rewear.service.LocalPutawayExchange.Outcome;
import hu.due.rewear.service.LocalPutawayExchange.Station;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalPutawayExchangeTest {

    @TempDir
    Path tempDir;

    private AppContext left;
    private AppContext right;
    private Station sender;
    private Station receiver;
    private InventoryPackage item;
    private List<WarehouseLocation> shelves;

    @BeforeEach
    void prepareTwoWorkspacesFromOneInventory() throws Exception {
        I18nManager.getInstance().loadBundledDefault();
        left = open("left", "manager");
        var actor = left.getSession().requireCurrentUser();
        shelves = left.getLocationDao().findByType(LocationType.STORAGE, true);
        var dict = left.getDictionaryDao();
        item = left.getInventoryService().createPackages(
                dict.findTargetGroups(true).get(0), dict.findGarmentTypes(true).get(0),
                dict.findQualityGrades(true).get(0), dict.findPackageTypes(true).get(0),
                left.getLocationDao().findByType(LocationType.OPERATOR_STATION, true).get(0),
                new BigDecimal("18.5"), 1, null, null, actor.id()).get(0);

        // These are independent files with the same starting package and location identities.
        Path peerFile = tempDir.resolve("right/warehouse.db");
        Files.createDirectories(peerFile.getParent());
        Files.copy(left.getDatabaseManager().getDatabasePath(), peerFile);
        right = open("right", "prodlead");
        UUID site = UUID.randomUUID();
        sender = new Station(site, UUID.randomUUID());
        receiver = new Station(site, UUID.randomUUID());
        left.getLocalPutawayExchange().enrol(sender);
        right.getLocalPutawayExchange().enrol(receiver);
    }

    @Test
    void anOfflinePutawaySurvivesRestartAndAppliesOnceAcrossTwoWorkspaces() {
        var to = shelves.get(0);
        Move moved = left.getLocalPutawayExchange().putaway(item.qrCode(), to.code());
        assertEquals(item.locationCode(), current(right).locationCode());

        left = open("left", "manager");
        var outgoing = left.getLocalPutawayExchange();
        var changes = outgoing.outgoingAfter(0);

        assertEquals(List.of(moved), changes.stream().map(LocalPutawayExchange.LocalMove::move).toList());
        assertTrue(outgoing.outgoingAfter(changes.get(0).cursor()).isEmpty());
        assertEquals(sender, moved.origin());
        assertEquals("manager", moved.actorUsername());
        assertEquals(to.code(), current(left).locationCode());
        int before = movements(right);

        var initial = right.getLocalPutawayExchange().receive(sender.stationId(), changes.get(0).move());

        assertEquals(Outcome.APPLIED, initial.outcome());
        assertEquals(item.locationCode(), initial.observedLocation());
        assertEquals(to.code(), current(right).locationCode());
        assertEquals(before + 1, movements(right));

        right = open("right", "prodlead");
        var incoming = right.getLocalPutawayExchange();
        assertEquals(initial, incoming.receive(sender.stationId(), moved));
        assertEquals(before + 1, movements(right), "The recovered receipt prevents a second movement");
        assertTrue(incoming.outgoingAfter(0).isEmpty(), "A received move is not sent back as a local scan");
    }

    @Test
    void selectedPutawayIsAtomicAndUsesOneOutgoingOperationPerPackage() {
        var exchange = left.getLocalPutawayExchange();
        var shelf = shelves.get(0);
        assertThrows(IllegalArgumentException.class,
                () -> exchange.putawaySelected(List.of(item.id(), Long.MAX_VALUE), shelf.id()));
        assertEquals(item.locationId(), current(left).locationId());
        assertTrue(exchange.outgoingAfter(0).isEmpty());

        assertEquals(1, exchange.putawaySelected(List.of(item.id(), item.id()), shelf.id()));
        assertEquals(shelf.id(), current(left).locationId());
        assertEquals(List.of(item.qrCode()), exchange.outgoingAfter(0).stream()
                .map(entry -> entry.move().packageQr()).toList());
    }

    @Test
    void rolesWithoutPutawayCannotMovePackagesOrEnrolAStation() {
        var exchange = left.getLocalPutawayExchange();
        left.getSession().login(left.getUserDao().findByUsername("helper01").orElseThrow());
        var shelf = shelves.get(0);
        assertThrows(SecurityException.class, () -> exchange.scanPutaway(item.qrCode(), shelf.code()));
        assertThrows(SecurityException.class, () -> exchange.putawaySelected(List.of(item.id()), shelf.id()));
        assertThrows(SecurityException.class, exchange::stationIdentity);
        assertThrows(SecurityException.class, () -> exchange.enrol(sender));
        assertEquals(item.locationId(), current(left).locationId());
    }

    @Test
    void twoOfflineMovesRetainBothLocationsForReview() {
        var to = shelves.get(0);
        var competing = shelves.get(1);
        Move moved = left.getLocalPutawayExchange().putaway(item.qrCode(), to.code());
        Move other = right.getLocalPutawayExchange().putaway(item.qrCode(), competing.code());
        int before = movements(right);

        var receipt = right.getLocalPutawayExchange().receive(sender.stationId(), moved);

        assertEquals(Outcome.HELD, receipt.outcome());
        assertEquals(to.code(), receipt.move().toLocation());
        assertEquals(other.toLocation(), receipt.observedLocation());
        assertEquals(competing.code(), current(right).locationCode());
        assertEquals(before, movements(right));

        right = open("right", "prodlead");
        assertEquals(List.of(receipt), right.getLocalPutawayExchange().heldForReview());
        assertEquals(receipt, right.getLocalPutawayExchange().receive(sender.stationId(), moved));
        assertEquals(List.of(receipt), right.getLocalPutawayExchange().heldForReview());
    }

    @Test
    void aPackageThatMovedAwayAndBackStillNeedsReview() {
        var to = shelves.get(0);
        Move moved = left.getLocalPutawayExchange().putaway(item.qrCode(), to.code());
        var other = right.getLocalPutawayExchange();
        other.putaway(item.qrCode(), shelves.get(1).code());
        right.getInventoryService().relocatePackage(item.id(), item.locationId(), "Returned to station",
                right.getSession().requireCurrentUser().id());
        assertEquals(item.locationCode(), current(right).locationCode());

        assertEquals(Outcome.HELD, other.receive(sender.stationId(), moved).outcome());
        assertEquals(item.locationCode(), current(right).locationCode());
    }

    @Test
    void aFailedSourceReceiptRollsBackThePhysicalMovement() {
        left.getDatabaseManager().runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        CREATE TRIGGER fixture_fail_putaway BEFORE INSERT ON putaway_exchange
                        WHEN NEW.outcome = 'LOCAL'
                        BEGIN SELECT RAISE(ABORT, 'disposable collection failure'); END
                        """);
            }
        });
        int before = movements(left);

        var exchange = left.getLocalPutawayExchange();

        assertThrows(hu.due.rewear.dao.DaoException.class, () -> exchange.putaway(item.qrCode(), shelves.get(0).code()));
        assertEquals(item.locationCode(), current(left).locationCode());
        assertEquals(before, movements(left));
        assertTrue(exchange.outgoingAfter(0).isEmpty());
    }

    @Test
    void aFailedReceiveReceiptRollsBackTheMoveAndCanBeRetried() {
        Move move = left.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(0).code());
        right.getDatabaseManager().runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        CREATE TRIGGER fixture_fail_receive BEFORE INSERT ON putaway_exchange
                        WHEN NEW.outcome = 'APPLIED'
                        BEGIN SELECT RAISE(ABORT, 'disposable receiving failure'); END
                        """);
            }
        });
        int before = movements(right);
        var incoming = right.getLocalPutawayExchange();

        assertThrows(hu.due.rewear.dao.DaoException.class, () -> incoming.receive(sender.stationId(), move));
        assertEquals(item.locationCode(), current(right).locationCode());
        assertEquals(before, movements(right));

        right.getDatabaseManager().runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("DROP TRIGGER fixture_fail_receive");
            }
        });
        assertEquals(Outcome.APPLIED, incoming.receive(sender.stationId(), move).outcome());
        assertEquals(before + 1, movements(right));
    }

    @Test
    void theExistingBackupBundleRestoresTheAppliedReceiptAndStationIdentity() throws Exception {
        Move move = left.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(0).code());
        var applied = right.getLocalPutawayExchange().receive(sender.stationId(), move);
        Path snapshot = tempDir.resolve("receiver.zip");
        right.getBackupService().backupBundle(snapshot);

        AppContext recovered = open("recovered", "superadmin");
        recovered.getBackupService().restoreBundle(snapshot);
        right = open("recovered", "prodlead");
        var exchange = right.getLocalPutawayExchange();

        assertEquals(receiver, exchange.enrol(receiver));
        assertEquals(move.toLocation(), current(right).locationCode());
        int before = movements(right);
        assertEquals(applied, exchange.receive(sender.stationId(), move));
        assertEquals(before, movements(right), "The restored receipt still prevents a duplicate movement");
    }

    @Test
    void aDifferentSiteOrReusedEventIdentityCannotApplyASecondMove() {
        var incoming = right.getLocalPutawayExchange();
        Move original = left.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(0).code());
        Move foreign = withDetails(original, new Station(UUID.randomUUID(), sender.stationId()), original.toLocation());

        assertThrows(IllegalArgumentException.class, () -> incoming.receive(sender.stationId(), foreign));
        assertThrows(IllegalArgumentException.class, () -> incoming.receive(receiver.stationId(), original));
        assertEquals(item.locationCode(), current(right).locationCode());
        assertThrows(IllegalStateException.class, () -> incoming.enrol(sender));

        var stored = incoming.receive(sender.stationId(), original);
        Move reused = withDetails(original, sender, shelves.get(1).code());

        assertThrows(IllegalArgumentException.class, () -> incoming.receive(sender.stationId(), reused));
        assertEquals(stored, incoming.receive(sender.stationId(), original));
        assertEquals(original.toLocation(), current(right).locationCode());
        assertFalse(stored.move().actorUsername().isBlank());
    }

    private static Move withDetails(Move source, Station station, String destination) {
        return new Move(station, source.operationId(), source.packageQr(), source.fromLocation(), destination,
                source.actorUsername(), source.priorMovements(), source.occurredAt());
    }

    private AppContext open(String folder, String username) {
        Path workspace = tempDir.resolve(folder);
        var ctx = new AppContext(new DatabaseManager(workspace.resolve("warehouse.db")),
                new AppPreferences(workspace.resolve("settings.properties")), I18nManager.getInstance());
        ctx.getSession().login(ctx.getUserDao().findByUsername(username).orElseThrow());
        return ctx;
    }

    private InventoryPackage current(AppContext ctx) {
        return ctx.getPackageDao().findById(item.id()).orElseThrow();
    }

    private int movements(AppContext ctx) {
        return ctx.getMovementDao().findByPackageId(item.id()).size();
    }
}
