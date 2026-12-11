package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.InventoryPackageDao.AmbiguousQrCodeException;
import hu.due.rewear.fixtures.PackageQrFixture;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.WarehouseLocation;
import hu.due.rewear.service.LocalPutawayExchange.Decision;
import hu.due.rewear.service.LocalPutawayExchange.Move;
import hu.due.rewear.service.LocalPutawayExchange.Outcome;
import hu.due.rewear.service.LocalPutawayExchange.ReviewChangedException;
import hu.due.rewear.service.LocalPutawayExchange.Station;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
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
                new BigDecimal("18"), 1, null, null, actor.id()).get(0);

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
    void keepingLocalStatePreservesTheSignedReceiptAndDecisionThroughBackupAndReplay() throws Exception {
        var outgoing = left.getPutawayTransfer();
        var incoming = right.getPutawayTransfer();
        outgoing.trust(incoming.stationCode());
        incoming.trust(outgoing.stationCode());
        left.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(0).code());
        right.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(1).code());
        Path file = tempDir.resolve("competing.rwp");
        var sent = outgoing.exportTo(file, receiver.stationId(), 0);
        assertEquals(1, incoming.receive(incoming.preview(file)).held());

        var exchange = right.getLocalPutawayExchange();
        var original = exchange.reviews().get(0);
        var preview = exchange.previewReview(original.id());
        assertEquals(shelves.get(1).code(), original.receipt().observedLocation());
        assertEquals("prodlead", preview.current().lastRelocation().username());
        int before = movements(right);
        exchange.resolve(preview, Decision.KEEP_LOCAL, "  Checked the package on the local shelf.  ");
        var saved = exchange.reviews().get(0);
        assertEquals(original.receipt(), saved.receipt());
        assertEquals(Decision.KEEP_LOCAL, saved.resolution().decision());
        assertEquals("Checked the package on the local shelf.", saved.resolution().reason());
        assertEquals("prodlead", saved.resolution().reviewer());
        assertEquals(shelves.get(1).code(), saved.resolution().resultingLocation());
        assertTrue(exchange.heldForReview().isEmpty());
        assertThrows(ReviewChangedException.class, () -> exchange.resolve(preview, Decision.USE_INCOMING, "Duplicate decision"));

        Path snapshot = tempDir.resolve("reviewed.zip");
        right.getBackupService().backupBundle(snapshot);
        right.getSession().login(right.getUserDao().findByUsername("superadmin").orElseThrow());
        right.getBackupService().restoreBundle(snapshot);
        right = open("right", "prodlead");
        var afterRestore = right.getPutawayTransfer();
        assertEquals(sent.lastCursor(), afterRestore.receive(afterRestore.preview(file)).receivedCursor());
        assertEquals(List.of(saved), right.getLocalPutawayExchange().reviews());
        assertEquals(before, movements(right));
        assertEquals(shelves.get(1).code(), current(right).locationCode());
    }

    @Test
    void usingTheIncomingShelfRecordsExactlyOneCorrectionAttributedToTheSupervisor() {
        var preview = holdCompetingPutaway();
        var exchange = right.getLocalPutawayExchange();
        assertTrue(preview.canUseIncoming());
        int before = movements(right);
        exchange.resolve(preview, Decision.USE_INCOMING, "Verified the received shelf with the operator.");

        var review = exchange.reviews().get(0);
        assertEquals(preview.review().receipt(), review.receipt());
        assertEquals(shelves.get(1).code(), review.resolution().priorLocation());
        assertEquals(shelves.get(0).code(), review.resolution().resultingLocation());
        assertEquals("IN_STOCK", review.resolution().priorStatus());
        assertEquals(shelves.get(0).code(), current(right).locationCode());
        assertEquals(before + 1, movements(right));
        var correction = exchange.previewReview(review.id()).current().lastRelocation();
        assertEquals("prodlead", correction.username());
        assertEquals(shelves.get(1).code(), correction.fromLocationCode());
        assertEquals(shelves.get(0).code(), correction.toLocationCode());
        assertEquals(preview.review().receipt(), exchange.receive(sender.stationId(), review.receipt().move()));
        assertEquals(before + 1, movements(right));
    }

    @Test
    void reviewRejectsStaleStockAndProtectsPackagesThatAreNoLongerInStock() {
        var preview = holdCompetingPutaway();
        var exchange = right.getLocalPutawayExchange();
        moveByHand(item.locationId(), "Returned for inspection");
        moveByHand(shelves.get(1).id(), "Returned to shelf");
        assertThrows(ReviewChangedException.class, () -> exchange.resolve(preview, Decision.USE_INCOMING, "Stale review"));
        assertEquals(1, exchange.heldForReview().size());

        right.getInventoryService().discardPackage(item.id(), "Package failed inspection",
                right.getSession().requireCurrentUser().id());
        var updated = exchange.previewReview(preview.review().id());
        assertEquals(PackageStatus.DISCARDED, updated.current().status());
        assertFalse(updated.canUseIncoming());
        assertThrows(ReviewChangedException.class, () -> exchange.resolve(updated, Decision.USE_INCOMING, "Invalid correction"));
        assertEquals(1, exchange.heldForReview().size());
        exchange.resolve(updated, Decision.KEEP_LOCAL, "Package was discarded after inspection.");
        assertEquals(PackageStatus.DISCARDED, current(right).status());
        assertEquals(shelves.get(1).code(), current(right).locationCode());
    }

    @Test
    void reviewRechecksTheDestinationAndPreventsCorrectionsToReservedStock() {
        var preview = holdCompetingPutaway();
        var exchange = right.getLocalPutawayExchange();
        var destination = shelves.get(0);
        right.getDatabaseManager().runInTransaction(conn -> {
            try (var update = conn.prepareStatement("UPDATE warehouse_locations SET active = 0 WHERE id = ?")) {
                update.setLong(1, destination.id());
                update.executeUpdate();
            }
        });
        assertThrows(ReviewChangedException.class, () -> exchange.resolve(preview, Decision.USE_INCOMING, "Inactive shelf"));
        assertEquals(1, exchange.heldForReview().size());

        right.getDatabaseManager().runInTransaction(conn -> {
            try (var update = conn.prepareStatement("UPDATE warehouse_locations SET active = 1 WHERE id = ?")) {
                update.setLong(1, destination.id());
                update.executeUpdate();
            }
            right.getPackageDao().updateStatus(conn, item.id(), PackageStatus.RESERVED, BusinessClock.now());
        });
        var reserved = exchange.previewReview(preview.review().id());
        assertFalse(reserved.canUseIncoming());
        assertThrows(ReviewChangedException.class, () -> exchange.resolve(reserved, Decision.USE_INCOMING, "Reserved package"));
        assertEquals(PackageStatus.RESERVED, current(right).status());
        assertEquals(shelves.get(1).code(), current(right).locationCode());
    }

    @Test
    void everyDecisionRequiresAReason() {
        var preview = holdCompetingPutaway();
        var exchange = right.getLocalPutawayExchange();
        assertThrows(IllegalArgumentException.class, () -> exchange.resolve(preview, Decision.KEEP_LOCAL, " \t "));
        assertThrows(IllegalArgumentException.class, () -> exchange.resolve(preview, Decision.KEEP_LOCAL, "x".repeat(501)));
        assertEquals(1, exchange.heldForReview().size());
    }

    @Test
    void onlySupervisorsCanReviewHeldPutaway() {
        var preview = holdCompetingPutaway();
        var exchange = right.getLocalPutawayExchange();
        right.getSession().login(right.getUserDao().findByUsername("forklift").orElseThrow());
        assertThrows(SecurityException.class, exchange::reviews);
        assertThrows(SecurityException.class, () -> exchange.previewReview(preview.review().id()));
        assertThrows(SecurityException.class, () -> exchange.resolve(preview, Decision.USE_INCOMING, "I moved the package"));
        assertEquals(shelves.get(1).code(), current(right).locationCode());
    }

    @Test
    void recordingTheDecisionAndCorrectingThePackageShareOneTransaction() {
        var preview = holdCompetingPutaway();
        var exchange = right.getLocalPutawayExchange();
        int before = movements(right);
        right.getDatabaseManager().runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        CREATE TRIGGER fixture_fail_resolution BEFORE INSERT ON putaway_resolution
                        BEGIN SELECT RAISE(ABORT, 'fixture rejected the resolution'); END
                        """);
            }
        });
        assertThrows(RuntimeException.class, () -> exchange.resolve(preview, Decision.USE_INCOMING, "Use verified shelf"));
        assertEquals(shelves.get(1).code(), current(right).locationCode());
        assertEquals(before, movements(right));
        assertEquals(1, exchange.heldForReview().size());

        right.getDatabaseManager().runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("DROP TRIGGER fixture_fail_resolution");
            }
        });
        exchange.resolve(preview, Decision.USE_INCOMING, "Use verified shelf");
        assertTrue(exchange.heldForReview().isEmpty());
        assertEquals(shelves.get(0).code(), current(right).locationCode());
        assertEquals(before + 1, movements(right));
    }

    private LocalPutawayExchange.ReviewPreview holdCompetingPutaway() {
        var source = left.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(0).code());
        var exchange = right.getLocalPutawayExchange();
        exchange.putaway(item.qrCode(), shelves.get(1).code());
        assertEquals(Outcome.HELD, exchange.receive(sender.stationId(), source).outcome());
        return exchange.previewReview(exchange.reviews().get(0).id());
    }

    @Test
    void aPackageThatMovedAwayAndBackStillNeedsReview() {
        var to = shelves.get(0);
        Move moved = left.getLocalPutawayExchange().putaway(item.qrCode(), to.code());
        var other = right.getLocalPutawayExchange();
        other.putaway(item.qrCode(), shelves.get(1).code());
        moveByHand(item.locationId(), "Returned to station");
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

    @Test
    void signedTransferChecksTrustAndIntegrityAndReplaysAcrossRestart() throws Exception {
        var outgoing = left.getPutawayTransfer();
        var incoming = right.getPutawayTransfer();
        String sourceCode = outgoing.stationCode();
        outgoing.trust(incoming.stationCode());
        var move = left.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(0).code());
        Path file = tempDir.resolve("putaway.rwp");
        var first = outgoing.exportTo(file, receiver.stationId(), 0);
        assertEquals(1, first.count());
        assertThrows(IllegalArgumentException.class, () -> incoming.preview(file));
        incoming.trust(sourceCode);
        assertEquals(0, incoming.peers().get(0).receivedCursor());

        byte[] intact = Files.readAllBytes(file);
        byte[] corrupt = intact.clone();
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(file, corrupt);
        assertThrows(IllegalArgumentException.class, () -> incoming.preview(file));
        Files.write(file, intact);
        var preview = incoming.preview(file);
        assertEquals(List.of(move), preview.moves());
        assertEquals(item.locationId(), current(right).locationId(), "Preview must not change stock.");
        Files.write(file, corrupt);

        int before = movements(right);
        assertEquals(new PutawayTransfer.ImportResult(1, 0, first.lastCursor()), incoming.receive(preview));
        assertEquals(before + 1, movements(right));
        assertEquals(shelves.get(0).id(), current(right).locationId());

        Files.write(file, intact);
        right = open("right", "prodlead");
        assertEquals(first.lastCursor(), right.getPutawayTransfer().peers().get(0).receivedCursor());
        assertEquals(right.getPutawayTransfer().receive(right.getPutawayTransfer().preview(file)),
                new PutawayTransfer.ImportResult(1, 0, first.lastCursor()));
        assertEquals(before + 1, movements(right));
        left = open("left", "manager");
        assertEquals(sourceCode, left.getPutawayTransfer().stationCode());
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> left.getPutawayTransfer().exportTo(file, receiver.stationId(), 0));
        assertTrue(java.util.Arrays.equals(intact, Files.readAllBytes(file)));
    }

    @Test
    void duplicateLegacyLabelsAreBlockedLocallyAndHeldOnSignedImport() throws Exception {
        String variant = item.qrCode().toLowerCase(Locale.ROOT);
        long duplicate = PackageQrFixture.addLegacyVariant(right.getDatabaseManager(), item.id(), variant);
        var outgoing = left.getPutawayTransfer();
        var incoming = right.getPutawayTransfer();
        outgoing.trust(incoming.stationCode());
        incoming.trust(outgoing.stationCode());
        var exchange = right.getLocalPutawayExchange();
        String shelf = shelves.get(0).code();
        int before = movements(right);

        assertThrows(AmbiguousQrCodeException.class, () -> exchange.scanPutaway(variant, shelf));
        var scan = right.getScannerService().scanCode(variant);
        assertEquals(ScannerService.ScanOutcome.AMBIGUOUS_QR, scan.outcome());
        assertTrue(scan.inventoryPackage() == null && scan.history().isEmpty());

        left.getLocalPutawayExchange().putaway(item.qrCode(), shelf);
        Path file = tempDir.resolve("ambiguous.rwp");
        var sent = outgoing.exportTo(file, receiver.stationId(), 0);
        var batch = incoming.preview(file);
        assertEquals(new PutawayTransfer.ImportResult(0, 1, sent.lastCursor()), incoming.receive(batch));
        assertEquals(new PutawayTransfer.ImportResult(0, 1, sent.lastCursor()), incoming.receive(batch));
        var review = exchange.reviews().get(0);
        assertEquals("AMBIGUOUS_QR", review.receipt().observedStatus());
        var preview = exchange.previewReview(review.id());
        assertTrue(preview.ambiguousQr());
        assertFalse(preview.canUseIncoming());
        assertThrows(ReviewChangedException.class, () -> exchange.resolve(preview, Decision.USE_INCOMING, "Duplicate label"));
        assertEquals(item.locationId(), current(right).locationId());
        assertEquals(item.locationId(), right.getPackageDao().findById(duplicate).orElseThrow().locationId());
        assertEquals(before, movements(right));
    }

    @Test
    void signedTransferRejectsGapsAndRollsBackAWholeBatchBeforeAdvancing() throws Exception {
        var outgoing = left.getPutawayTransfer();
        var incoming = right.getPutawayTransfer();
        outgoing.trust(incoming.stationCode());
        incoming.trust(outgoing.stationCode());
        var leftExchange = left.getLocalPutawayExchange();
        leftExchange.putaway(item.qrCode(), shelves.get(0).code());
        long first = leftExchange.outgoingAfter(0).get(0).cursor();
        left.getInventoryService().relocatePackage(item.id(), item.locationId(), "Return to station",
                left.getSession().requireCurrentUser().id());
        leftExchange.putaway(item.qrCode(), shelves.get(1).code());
        Path later = tempDir.resolve("later.rwp");
        outgoing.exportTo(later, receiver.stationId(), first);
        assertThrows(IllegalArgumentException.class, () -> incoming.preview(later));

        Path full = tempDir.resolve("full.rwp");
        long last = outgoing.exportTo(full, receiver.stationId(), 0).lastCursor();
        var checked = incoming.preview(full);
        right.getDatabaseManager().runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        CREATE TRIGGER fixture_fail_held BEFORE INSERT ON putaway_exchange
                        WHEN NEW.outcome = 'HELD'
                        BEGIN SELECT RAISE(ABORT, 'disposable hold failure'); END
                        """);
            }
        });
        int before = movements(right);
        assertThrows(hu.due.rewear.dao.DaoException.class, () -> incoming.receive(checked));
        assertEquals(0, incoming.peers().get(0).receivedCursor());
        assertEquals(item.locationId(), current(right).locationId());
        assertEquals(before, movements(right));
        right.getDatabaseManager().runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("DROP TRIGGER fixture_fail_held");
            }
        });
        assertEquals(new PutawayTransfer.ImportResult(1, 1, last), incoming.receive(checked));
        assertEquals(shelves.get(0).id(), current(right).locationId());
        assertEquals(shelves.get(1).code(), right.getLocalPutawayExchange().heldForReview().get(0).move().toLocation());
    }

    @Test
    void signedTransferRejectsDifferentRecipientAndPeerKeySubstitution() throws Exception {
        var outgoing = left.getPutawayTransfer();
        var incoming = right.getPutawayTransfer();
        outgoing.trust(incoming.stationCode());
        String sourceCode = outgoing.stationCode();
        String foreign = sourceCode.replace(sender.siteId().toString(), UUID.randomUUID().toString());
        assertThrows(IllegalArgumentException.class, () -> incoming.trust(foreign));
        incoming.trust(sourceCode);
        var alienKey = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic();
        String impostor = sourceCode.substring(0, sourceCode.lastIndexOf(':') + 1)
                + java.util.Base64.getEncoder().encodeToString(alienKey.getEncoded());
        assertThrows(IllegalArgumentException.class, () -> incoming.trust(impostor));

        AppContext third = open("third", "prodlead");
        third.getLocalPutawayExchange().enrol(new Station(sender.siteId(), UUID.randomUUID()));
        third.getPutawayTransfer().trust(sourceCode);
        left.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(0).code());
        Path file = tempDir.resolve("for-right.rwp");
        outgoing.exportTo(file, receiver.stationId(), 0);
        assertThrows(IllegalArgumentException.class, () -> third.getPutawayTransfer().preview(file));

        var approved = incoming.preview(file);
        right.getSession().login(right.getUserDao().findByUsername("forklift").orElseThrow());
        assertThrows(SecurityException.class, () -> incoming.receive(approved));
        assertEquals(item.locationId(), current(right).locationId());
    }

    @Test
    void restoredSenderCannotReuseAnAlreadyReceivedPositionForANewMove() throws Exception {
        var incoming = right.getPutawayTransfer();
        var outgoing = left.getPutawayTransfer();
        outgoing.trust(incoming.stationCode());
        incoming.trust(outgoing.stationCode());
        Path snapshot = tempDir.resolve("before-scan.zip");
        left.getBackupService().backupBundle(snapshot);

        left.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(0).code());
        Path original = tempDir.resolve("original.rwp");
        long position = outgoing.exportTo(original, receiver.stationId(), 0).lastCursor();
        incoming.receive(incoming.preview(original));

        left.getSession().login(left.getUserDao().findByUsername("superadmin").orElseThrow());
        left.getBackupService().restoreBundle(snapshot);
        left = open("left", "manager");
        left.getLocalPutawayExchange().putaway(item.qrCode(), shelves.get(1).code());
        Path replacement = tempDir.resolve("after-stale-restore.rwp");
        assertEquals(position, left.getPutawayTransfer().exportTo(replacement, receiver.stationId(), 0).lastCursor());

        int before = movements(right);
        var preview = incoming.preview(replacement);
        assertThrows(IllegalArgumentException.class, () -> incoming.receive(preview));
        assertEquals(position, incoming.peers().get(0).receivedCursor());
        assertEquals(before, movements(right));
        assertTrue(right.getLocalPutawayExchange().heldForReview().isEmpty());
    }

    @Test
    void stationSigningKeyIsExcludedFromWorkspaceBackup() throws Exception {
        left.getPutawayTransfer().stationCode();
        Path snapshot = tempDir.resolve("sender.zip");
        left.getBackupService().backupBundle(snapshot);

        AppContext recovered = open("recovered-key", "superadmin");
        recovered.getBackupService().restoreBundle(snapshot);
        var reopened = open("recovered-key", "prodlead");
        assertEquals(sender, reopened.getLocalPutawayExchange().stationIdentity().orElseThrow());
        assertThrows(hu.due.rewear.dao.DaoException.class, () -> reopened.getPutawayTransfer().stationCode());
        assertFalse(Files.exists(reopened.getDatabaseManager().getDatabasePath()
                .resolveSibling(".warehouse.db-station-keys").resolve(sender.stationId() + ".properties")));
    }

    private static Move withDetails(Move source, Station station, String destination) {
        return new Move(station, source.operationId(), source.packageQr(), source.fromLocation(), destination,
                source.actorUsername(), source.priorMovements(), source.occurredAt());
    }

    /** A move made by the warehouse manager, after which the signed-in reviewer is back. */
    private void moveByHand(long locationId, String note) {
        var reviewer = right.getSession().requireCurrentUser();
        var manager = right.getUserDao().findByUsername("manager").orElseThrow();
        right.getSession().login(manager);
        right.getInventoryService().relocatePackage(item.id(), locationId, note, manager.id());
        right.getSession().login(reviewer);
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
