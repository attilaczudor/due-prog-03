package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.CollectionContainer;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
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
