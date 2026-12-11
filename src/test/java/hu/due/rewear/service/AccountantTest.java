package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccountantTest {

    @TempDir
    Path temp;

    private AppContext ctx;

    @BeforeEach
    void setUp() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(temp.resolve("accountant.db")),
                new AppPreferences(temp.resolve("accountant.properties")), i18n);
    }

    private void reopen() {
        ctx = new AppContext(new DatabaseManager(temp.resolve("accountant.db")),
                new AppPreferences(temp.resolve("accountant.properties")), I18nManager.getInstance());
    }

    private User signIn(String username) {
        User user = ctx.getUserDao().findByUsername(username).orElseThrow();
        ctx.getSession().login(user);
        return user;
    }

    private Invoice issuedInvoice(long userId) {
        LocalDate today = BusinessClock.today();
        return ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Pontos Kft.", "11111111-2-07", "2400 Dunaújváros", "buyer@test.hu", "Sorted clothing",
                BigDecimal.ONE, "db", new BigDecimal("1000"), new BigDecimal("27"), "HU-27", "HUF",
                today, today.plusDays(14), InvoiceStatus.ISSUED, userId);
    }

    private static String key(Runnable call) {
        RuntimeException refused = assertThrows(RuntimeException.class, call::run);
        return refused instanceof LocalizedError error ? error.messageKey() : refused.getClass().getSimpleName();
    }

    @Test
    void theDemoAccountantSeesTheBooksAndNothingFromTheWarehouse() {
        User accountant = signIn("accountant");
        assertEquals(RoleCode.ACCOUNTANT, accountant.roleCode());
        Set<AppModule> expected = EnumSet.of(AppModule.DASHBOARD, AppModule.CUSTOMERS, AppModule.INVOICES,
                AppModule.PAYROLL, AppModule.NOTIFICATIONS, AppModule.MESSAGES);
        assertEquals(expected, ctx.getRoleModuleService().getEnabledModules(RoleCode.ACCOUNTANT));
        for (AppModule module : AppModule.values()) {
            assertEquals(expected.contains(module), module.allowsRole(RoleCode.ACCOUNTANT),
                    "Super Admin must not be able to give the accountant " + module);
            assertEquals(expected.contains(module), ctx.getSession().canAccessModule(module), module.name());
        }
        assertFalse(RoleCode.ACCOUNTANT.isEmployee());
        assertTrue(RoleCode.SORTER.isEmployee());
    }

    @Test
    void theAccountantReadsInvoicesAndChangesNone() {
        Invoice invoice = issuedInvoice(signIn("manager").id());
        User accountant = signIn("accountant");

        assertFalse(ctx.getInvoiceService().mayManage(accountant.id()));
        assertEquals(1, ctx.getInvoiceDao().findAll().stream().filter(i -> i.id() == invoice.id()).count());
        assertThrows(SecurityException.class,
                () -> ctx.getInvoiceService().changeStatus(invoice.id(), InvoiceStatus.PAID, accountant.id()));
        assertThrows(SecurityException.class,
                () -> ctx.getInvoiceService().issueCreditNote(invoice.id(), accountant.id()));
        assertEquals(InvoiceStatus.ISSUED, ctx.getInvoiceDao().findById(invoice.id()).orElseThrow().status());

        assertTrue(ctx.getInvoiceService().mayManage(signIn("manager").id()), "the manager still can");
    }

    @Test
    void payrollIsReadableToTheAccountantButNotChangeable() {
        signIn("payroll");
        ctx.getPayrollService().addDepartment("Packing", null);
        long worker = ctx.getUserDao().findByUsername("sorter01").orElseThrow().id();

        User accountant = signIn("accountant");
        PayrollService payroll = ctx.getPayrollService();
        var workspace = payroll.workspace(BusinessClock.today());
        assertTrue(workspace.departments().stream().anyMatch(d -> d.name().equals("Packing")));
        assertTrue(workspace.workers().stream().noneMatch(w -> w.id() == accountant.id()),
                "an outside adviser is not on the payroll");
        assertTrue(workspace.workers().stream().anyMatch(w -> w.id() == worker));

        long department = workspace.departments().get(0).id();
        assertEquals("error.read_only", key(() -> payroll.addDepartment("Other", null)));
        assertEquals("error.read_only", key(() -> payroll.saveMonthlyGross(worker, BusinessClock.today(), 400_000)));
        assertEquals("error.read_only", key(() -> payroll.saveRate(department, RoleCode.SORTER,
                BusinessClock.today(), 20_000, BigDecimal.ZERO)));
        assertEquals("error.read_only", key(() -> payroll.saveShift(0, worker, BusinessClock.today(), department,
                RoleCode.SORTER, new BigDecimal("100"), false)));
        assertEquals("error.read_only", key(() -> payroll.deleteShift(1)));
        assertEquals(workspace.departments().size(),
                payroll.workspace(BusinessClock.today()).departments().size());
    }

    @Test
    void theAccountantCannotAddARecordByCheckingAVatNumber() {
        signIn("accountant");
        assertEquals("error.read_only", key(() -> ctx.getVatCheckService().check(1)));
    }

    @Test
    void theDemoHasOneAccountantAndStartingAgainAddsNoMore() throws Exception {
        long before = ctx.getUserDao().findAll().stream().filter(u -> u.roleCode() == RoleCode.ACCOUNTANT).count();
        assertEquals(1, before);
        reopen();
        assertEquals(1, ctx.getUserDao().findAll().stream().filter(u -> u.roleCode() == RoleCode.ACCOUNTANT).count());

        // Someone who has renamed the demo accountant has not asked for a second one.
        try (var conn = ctx.getDatabaseManager().getConnection(); var st = conn.createStatement()) {
            st.executeUpdate("UPDATE users SET username = 'ilona' WHERE username = 'accountant'");
        }
        reopen();
        assertEquals(1, ctx.getUserDao().findAll().stream().filter(u -> u.roleCode() == RoleCode.ACCOUNTANT).count());
    }
}
