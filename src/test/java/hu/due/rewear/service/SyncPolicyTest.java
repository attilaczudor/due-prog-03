package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.ChangeLog;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.SyncPolicy;
import hu.due.rewear.dao.ChangeLogDao;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.LocationType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rule for what happens when two machines have changed the same row.
 *
 * <p>Two classes and not three. The third — "the owner's change wins" — is the one everybody reaches for,
 * and it cannot be applied from what the log records: a machine is not a person, and a sorter's own run
 * edited by the shift leader from the office is not the same case as the same run edited twice by two
 * sorters. Even with the person recorded, which the log now does, who outranks whom is the site's to say.
 *
 * <p>What is left is a question about the data rather than about the company: a table nobody updates cannot
 * be disagreed about. These tests hold that claim to the code rather than to a comment.
 */
class SyncPolicyTest {

    @Test
    void everyLoggedTableSaysHowTwoCopiesOfItComeBackTogether() {
        assertEquals(ChangeLog.LOGGED_TABLES.stream().sorted().toList(),
                SyncPolicy.tables().stream().sorted().toList(),
                "A table worth logging is a table worth saying how to merge, and the other way round");

        for (String table : ChangeLog.LOGGED_TABLES) {
            SyncPolicy.Rule rule = SyncPolicy.rule(table);
            assertFalse(rule.reason() == null || rule.reason().isBlank(),
                    table + " has a rule with no reason, which is a rule nobody can argue with");
            assertTrue(rule.reason().length() > 40,
                    table + "'s reason has to be worth reading when somebody is settling a disagreement");
        }
    }

    @Test
    void aTableNobodyHasARuleForIsRefusedRatherThanGuessedAt() {
        assertThrows(IllegalArgumentException.class, () -> SyncPolicy.rule("invoices"),
                "Invoices are not synced, and quietly treating them as mergeable would be worse than saying so");
    }

    @Test
    void theInsertOnlyTablesReallyAreInsertOnly(@TempDir Path tempDir) {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        var ctx = new AppContext(new DatabaseManager(tempDir.resolve("policy.db")),
                new AppPreferences(tempDir.resolve("policy.properties")), i18n);
        var manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(manager);
        var log = ctx.getChangeLogDao();
        long from = log.latestSequence();
        var locations = ctx.getLocationDao();
        var shelf = locations.findByType(LocationType.STORAGE, true).get(0);
        var dict = ctx.getDictionaryDao();
        var pkg = ctx.getInventoryService().createPackages(
                dict.findTargetGroups(true).get(0), dict.findGarmentTypes(true).get(0),
                dict.findQualityGrades(true).get(0), dict.findPackageTypes(true).get(0),
                locations.findByType(LocationType.OPERATOR_STATION, true).get(0),
                new BigDecimal("18.5"), 1, null, null, manager.id()).get(0);
        ctx.getInventoryService().relocatePackage(pkg.id(), shelf.id(), "Put away", manager.id());
        long stocktake = ctx.getStocktakeService().open(null, shelf.id(), null).id();
        ctx.getStocktakeService().count(stocktake, pkg.qrCode(), pkg.weightKg(), false, null);
        ctx.getStocktakeService().close(stocktake);

        var sorting = ctx.getSortingService();
        long lot = sorting.receive("RAW-SYNC-TEST", "Mixed", "Intake", new BigDecimal("900"));
        sorting.storeLot(lot, shelf.id());
        ctx.getSession().login(ctx.getUserDao().findByUsername("sorter01").orElseThrow());
        sorting.cancelRequest(sorting.requestSupply(lot));

        Set<String> appendOnly = SyncPolicy.tables().stream().filter(SyncPolicy::isAppendOnly).collect(Collectors.toSet());
        assertEquals(Set.of("stock_movements", "sorting_request_helpers"), appendOnly);
        var writes = log.since(from, 1000).stream().filter(c -> appendOnly.contains(c.tableName())).toList();
        assertEquals(appendOnly, writes.stream().map(ChangeLogDao.Change::tableName).collect(Collectors.toSet()));
        assertEquals(List.of(), writes.stream().filter(c -> c.operation() != ChangeLogDao.Operation.INSERT).toList(),
                "An append-only table can only emit inserts during a warehouse operation");
    }

    @Test
    void everythingElseIsHeldForAPersonRatherThanDecidedByRule() {
        List<String> held = SyncPolicy.tables().stream()
                .filter(table -> !SyncPolicy.isAppendOnly(table)).toList();

        assertEquals(12, held.size(), held.toString());
        assertTrue(held.contains("inventory_packages"), "A package is in one place");
        assertTrue(held.contains("sorting_raw_lots"),
                "What is left of a collection is a running total, and the log carries what changed rather"
                        + " than by how much");
        assertTrue(held.contains("stocktake_counts"), "A recount updates the same package and session");
        assertTrue(held.contains("shift_handovers"), "One sheet per shift, and the database says so");
    }
}
