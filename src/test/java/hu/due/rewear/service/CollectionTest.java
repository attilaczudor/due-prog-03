package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.CollectionContainer;
import hu.due.rewear.model.CollectionRun;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.RunState;
import hu.due.rewear.model.StopOutcome;
import hu.due.rewear.model.User;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CollectionTest {

    @TempDir
    Path temp;

    private AppContext ctx;
    private CollectionService collection;

    @BeforeEach
    void setUp() {
        ctx = open();
        collection = ctx.getCollectionService();
        signIn("manager");
    }

    private AppContext open() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        return new AppContext(new DatabaseManager(temp.resolve("collection.db")),
                new AppPreferences(temp.resolve("collection.properties")), i18n);
    }

    private User signIn(String username) {
        User user = ctx.getUserDao().findByUsername(username).orElseThrow();
        ctx.getSession().login(user);
        return user;
    }

    private CollectionContainer container(String code) {
        return collection.containers().stream().filter(c -> c.code().equals(code)).findFirst().orElseThrow();
    }

    private static String key(Executable call) {
        RuntimeException refused = assertThrows(RuntimeException.class, call::run);
        return ((LocalizedError) refused).messageKey();
    }

    private interface Executable {
        void run();
    }

    @Test
    void theDemoHasFiveDriversWithTheirVansAndContainersOnlyOnce() {
        assertEquals(5, collection.drivers().size());
        assertEquals(5, collection.vans().size());
        assertEquals(15, collection.containers().size());

        ctx = open();
        collection = ctx.getCollectionService();
        signIn("manager");
        assertEquals(15, collection.containers().size(), "starting again adds nothing");
    }

    @Test
    void aDriverSeesTheirOwnContainersAndChangesNothing() {
        User first = signIn("collector01");
        List<CollectionContainer> mine = collection.containers();
        assertEquals(3, mine.size());
        assertTrue(mine.stream().allMatch(c -> c.driverId() == first.id()));
        assertEquals("error.collection.denied",
                key(() -> collection.saveContainer(null, "KT-900", "Somewhere", null, null, null, true, null)));
        assertEquals("error.collection.denied", key(() -> collection.vans()));

        signIn("operator");
        assertEquals("error.collection.denied", key(() -> collection.containers()));
    }

    @Test
    void onlyACollectionDriverLooksAfterAContainerAndNumbersAreUnique() {
        long forklift = ctx.getUserDao().findByUsername("forklift").orElseThrow().id();
        assertEquals("error.collection.not_a_driver",
                key(() -> collection.saveContainer(null, "KT-900", "Fő út 1.", null, null, forklift, true, null)));
        assertEquals("error.collection.duplicate_code",
                key(() -> collection.saveContainer(null, "kt-001", "Fő út 1.", null, null, null, true, null)));
        assertEquals("error.collection.position", key(() -> collection.saveContainer(null, "KT-900", "Fő út 1.",
                new BigDecimal("46.9"), null, null, true, null)));
        assertEquals("error.collection.position", key(() -> collection.saveContainer(null, "KT-900", "Fő út 1.",
                new BigDecimal("91"), new BigDecimal("18"), null, true, null)));
        assertEquals("error.collection.duplicate_plate",
                key(() -> collection.saveVan(null, "rwr-101", "Ford Transit", 1000, true)));
        assertEquals("error.collection.payload",
                key(() -> collection.saveVan(null, "ABC-123", "Ford Transit", 0, true)));

        long id = collection.saveContainer(null, "kt-900", "Fő út 1.", new BigDecimal("46.961"),
                new BigDecimal("18.935"), null, true, " by the school ");
        CollectionContainer saved = container("KT-900");
        assertEquals(id, saved.id());
        assertEquals("by the school", saved.note());
        assertEquals(0, new BigDecimal("18.935").compareTo(saved.longitude()));
    }

    @Test
    void theDatabaseItselfRefusesAPayloadThatIsNotAWholePositiveNumber() throws Exception {
        try (var conn = ctx.getDatabaseManager().getConnection(); var st = conn.createStatement()) {
            for (String bad : new String[]{"0", "12x", "1.5", "-3", ""}) {
                assertThrows(java.sql.SQLException.class, () -> st.executeUpdate(
                        "INSERT INTO collection_vans (plate, name, payload_kg, active, created_at) VALUES ('X-" + bad
                                + "', 'x', '" + bad + "', 1, '2026-12-11T00:00:00')"), "payload '" + bad + "'");
            }
        }
    }

    @Test
    void theScreenCannotBeSwitchedOnForARoleThatWouldBeRefused() {
        for (RoleCode role : RoleCode.values()) {
            assertEquals(role.isManagement() || role == RoleCode.COLLECTION_DRIVER,
                    AppModule.COLLECTION.allowsRole(role), role.name());
        }
    }

    @Test
    void anAddressListAddsAndUpdatesByNumber() throws IOException {
        long second = ctx.getUserDao().findByUsername("collector02").orElseThrow().id();
        Path file = write("﻿code;address;latitude;longitude;driver\n"
                + "KT-001;\"2400 Dunaújváros, Vasmű út 14.\";46,9612;18,9355;collector02\n"
                + "KT-100;Rácalmás, Fő út 3.;;;\n\n");

        CollectionService.ImportResult result = collection.importContainers(file);

        assertEquals(new CollectionService.ImportResult(1, 1), result);
        CollectionContainer moved = container("KT-001");
        assertEquals("2400 Dunaújváros, Vasmű út 14.", moved.address());
        assertEquals(second, moved.driverId());
        assertEquals(0, new BigDecimal("46.9612").compareTo(moved.latitude()));
        assertNull(container("KT-100").driverId());

        collection.importContainers(write("address,code\nÚj utca 1.,KT-001\n"));
        assertEquals(second, container("KT-001").driverId(), "a column left out keeps what is stored");
        assertEquals(0, new BigDecimal("46.9612").compareTo(container("KT-001").latitude()));
    }

    @Test
    void oneWrongRowImportsNothing() throws IOException {
        Path file = write("code,address,driver\nKT-200,Egy utca 1.,collector01\nKT-201,Két utca 2.,forklift\n");

        assertEquals("error.collection.import_driver", key(() -> importing(file)));
        assertTrue(collection.containers().stream().noneMatch(c -> c.code().equals("KT-200")));

        Path twice = write("code,address\nKT-200,Egy utca 1.\nkt-200,Két utca 2.\n");
        assertEquals("error.collection.import_duplicate", key(() -> importing(twice)));
        assertTrue(collection.containers().stream().noneMatch(c -> c.code().equals("KT-200")));
        Path columns = write("number,street\n1,Egy utca\n");
        assertEquals("error.collection.import_columns", key(() -> importing(columns)));
        Path latin = temp.resolve("latin.csv");
        Files.write(latin, "code,address\nKT-300,Vasmű út\n".getBytes(Charset.forName("windows-1250")));
        assertEquals("error.collection.import_encoding", key(() -> importing(latin)));
    }

    @Test
    void theDemoSeedsOneRunInEachLiveState() {
        List<CollectionRun> runs = collection.runs();
        assertEquals(3, runs.size());
        assertTrue(runs.stream().anyMatch(r -> r.state() == RunState.PLANNED));
        assertTrue(runs.stream().anyMatch(r -> r.state() == RunState.OUT));
        CollectionRun returned = runs.stream().filter(r -> r.state() == RunState.RETURNED)
                .findFirst().orElseThrow();
        // The returned demo run is fully emptied and carries one cash payment.
        CollectionService.RunDetail detail = collection.runDetail(returned.id());
        assertEquals(returned.stops(), returned.marked());
        assertEquals(1, detail.payments().size());
        assertEquals("HUF", detail.payments().get(0).currency());

        ctx = open();
        collection = ctx.getCollectionService();
        signIn("manager");
        assertEquals(3, collection.runs().size(), "starting again adds no runs");
    }

    @Test
    void aRunGoesFromPlannedToReturnedCarryingItsStopsAndMoney() {
        long driver = userId("collector04");
        long van = collection.saveVan(null, "FR-001", "Fresh van", 1000, true);
        long runId = collection.planRun(driver, van, BusinessClock.today());

        CollectionService.RunDetail planned = collection.runDetail(runId);
        assertEquals(RunState.PLANNED, planned.run().state());
        assertEquals(3, planned.stops().size(), "the driver's three containers became the stops");
        long firstStop = planned.stops().get(0).id();
        assertEquals("error.collection.run_state",
                key(() -> collection.markStop(firstStop, StopOutcome.EMPTIED, 2, null)));

        collection.startRun(runId);
        assertEquals(RunState.OUT, collection.runDetail(runId).run().state());
        collection.markStop(firstStop, StopOutcome.EMPTIED, 4, "full to the brim");
        collection.addPayment(firstStop, new BigDecimal("5000"), "huf", "Önkormányzat", "R-1");

        CollectionService.RunDetail out = collection.runDetail(runId);
        assertEquals(1, out.run().marked());
        assertEquals("HUF", out.payments().get(0).currency(), "the currency is upper-cased");
        assertEquals(StopOutcome.EMPTIED, out.stops().get(0).outcome());
        assertEquals(4, out.stops().get(0).bags());
        assertNull(out.stops().get(1).bags(), "an unmarked stop has no bag count");
        assertTrue(out.stops().stream().noneMatch(s -> s.marked() && s.outcome() == null));

        collection.finishRun(runId, new BigDecimal("42.5"));
        CollectionService.RunDetail done = collection.runDetail(runId);
        assertEquals(RunState.RETURNED, done.run().state());
        assertEquals(0, new BigDecimal("42.5").compareTo(done.run().distanceKm()));
        assertNotNull(done.run().departedAt());
        assertNotNull(done.run().returnedAt());
    }

    @Test
    void planningRefusesABadDriverAnInactiveVanOrADoubleBooking() {
        long freshVan = collection.saveVan(null, "FR-002", "Fresh van", 1000, true);
        long onTheRoad = collection.runs().stream().filter(r -> r.state() == RunState.OUT)
                .findFirst().orElseThrow().driverId();
        assertEquals("error.collection.run_open",
                key(() -> collection.planRun(onTheRoad, freshVan, BusinessClock.today())));
        assertEquals("error.collection.not_a_driver",
                key(() -> collection.planRun(userId("forklift"), freshVan, BusinessClock.today())));
        long inactive = collection.saveVan(null, "ZZ-999", "Retired", 900, false);
        assertEquals("error.collection.van_inactive",
                key(() -> collection.planRun(userId("collector04"), inactive, BusinessClock.today())));
        assertEquals("error.collection.run_day",
                key(() -> collection.planRun(userId("collector04"), freshVan, null)));
    }

    @Test
    void aStopAndItsPaymentAreChecked() {
        CollectionRun out = collection.runs().stream().filter(r -> r.state() == RunState.OUT)
                .findFirst().orElseThrow();
        long stop = collection.runDetail(out.id()).stops().get(0).id();
        assertEquals("error.collection.outcome", key(() -> collection.markStop(stop, null, 1, null)));
        assertEquals("error.collection.bags",
                key(() -> collection.markStop(stop, StopOutcome.EMPTIED, -1, null)));
        assertEquals("error.collection.payment_amount",
                key(() -> collection.addPayment(stop, BigDecimal.ZERO, "HUF", "X", null)));
        assertEquals("error.collection.currency",
                key(() -> collection.addPayment(stop, new BigDecimal("10"), "forint", "X", null)));
        assertEquals("error.collection.required",
                key(() -> collection.addPayment(stop, new BigDecimal("10"), "HUF", "  ", null)));
        assertEquals("error.collection.distance",
                key(() -> collection.finishRun(out.id(), new BigDecimal("-1"))));
    }

    @Test
    void aDriverSeesAndReachesOnlyTheirOwnRuns() {
        CollectionRun returned = collection.runs().stream().filter(r -> r.state() == RunState.RETURNED)
                .findFirst().orElseThrow();
        CollectionRun onTheRoad = collection.runs().stream().filter(r -> r.state() == RunState.OUT)
                .findFirst().orElseThrow();
        User owner = signIn(ctx.getUserDao().findById(returned.driverId()).orElseThrow().username());
        List<CollectionRun> mine = collection.runs();
        assertTrue(mine.stream().allMatch(r -> r.driverId() == owner.id()));
        assertNotNull(collection.runDetail(returned.id()));
        assertEquals("error.collection.denied", key(() -> collection.runDetail(onTheRoad.id())));
        assertEquals("error.collection.denied",
                key(() -> collection.planRun(owner.id(), 1, BusinessClock.today())));
    }

    @Test
    void theRunSheetGrowsByThePageAsStopsAreAdded() {
        assertEquals(1, RunSheetPdfExporter.pageCount(0));
        assertEquals(1, RunSheetPdfExporter.pageCount(16));
        assertEquals(2, RunSheetPdfExporter.pageCount(17));
        assertEquals(2, RunSheetPdfExporter.pageCount(40));
        assertEquals(3, RunSheetPdfExporter.pageCount(41));
    }

    private long userId(String username) {
        return ctx.getUserDao().findByUsername(username).orElseThrow().id();
    }

    private void importing(Path file) {
        try {
            collection.importContainers(file);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private Path write(String text) throws IOException {
        Path file = Files.createTempFile(temp, "list", ".csv");
        Files.writeString(file, text, StandardCharsets.UTF_8);
        return file;
    }
}
