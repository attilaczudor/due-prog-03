package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.AbstractButton;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Container;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The partner and payroll screens show an accountant no button that changes anything. */
class AccountantViewTest {

    @TempDir
    Path tempDir;

    private static List<AbstractButton> buttons(Component component) {
        List<AbstractButton> found = new ArrayList<>();
        if (component instanceof AbstractButton button) {
            found.add(button);
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                found.addAll(buttons(child));
            }
        }
        return found;
    }

    private static boolean shows(List<AbstractButton> buttons, String text) {
        return buttons.stream().anyMatch(b -> b.isVisible() && b.getText() != null && b.getText().contains(text));
    }

    @Test
    void theScreensHideEveryChangeForTheAccountantAndKeepThemForTheOffice() throws Exception {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("en");
        AppContext ctx = new AppContext(new DatabaseManager(tempDir.resolve("view.db")),
                new AppPreferences(tempDir.resolve("view.properties")), i18n);
        String add = i18n.t("common.add").toUpperCase(Locale.ROOT);
        String check = i18n.t("vat.check.btn").toUpperCase(Locale.ROOT);
        String statement = i18n.t("partners.statement.btn").toUpperCase(Locale.ROOT);
        String addShift = i18n.t("payroll.add_shift");
        String editMonthly = i18n.t("payroll.edit_monthly");
        String showDay = i18n.t("payroll.show_day");

        for (String username : List.of("accountant", "payroll")) {
            boolean accountant = username.equals("accountant");
            ctx.getSession().login(ctx.getUserDao().findByUsername(username).orElseThrow());
            AtomicReference<List<AbstractButton>> partners = new AtomicReference<>();
            AtomicReference<List<AbstractButton>> payroll = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> {
                var customers = new CustomersView(ctx);
                customers.applyTranslations();
                partners.set(buttons(customers));
                var payrollView = new PayrollView(ctx);
                payrollView.applyTranslations();
                payroll.set(buttons(payrollView));
            });
            AsyncUiRunner.awaitPending();
            assertEquals(!accountant, shows(partners.get(), add), username + " partner add");
            assertEquals(!accountant, shows(partners.get(), check), username + " VAT check");
            assertTrue(shows(partners.get(), statement), username + " may always read a partner statement");
            assertEquals(!accountant, shows(payroll.get(), addShift), username + " add shift");
            assertEquals(!accountant, shows(payroll.get(), editMonthly), username + " edit monthly pay");
            assertTrue(shows(payroll.get(), showDay), username + " may always pick the day");
            if (accountant) {
                assertFalse(shows(partners.get(), i18n.t("common.edit").toUpperCase(Locale.ROOT)));
            }
        }

        String newInvoice = i18n.t("invoice.new").toUpperCase(Locale.ROOT);
        for (String username : List.of("accountant", "manager")) {
            ctx.getSession().login(ctx.getUserDao().findByUsername(username).orElseThrow());
            AtomicReference<List<AbstractButton>> invoices = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> {
                var view = new InvoicesView(ctx);
                view.applyTranslations();
                invoices.set(buttons(view));
            });
            assertEquals(!username.equals("accountant"), shows(invoices.get(), newInvoice), username + " new invoice");
            // The screens load in the background; the temporary folder must not be removed under them.
            AsyncUiRunner.awaitPending();
        }
    }
}
