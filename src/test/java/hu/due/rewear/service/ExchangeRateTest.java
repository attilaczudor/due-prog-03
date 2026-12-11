package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.CurrencyCode;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A foreign-currency invoice records the National Bank's rate, or the one a person chose; never a guess. */
class ExchangeRateTest {

    private static final LocalDate SUNDAY = LocalDate.of(2026, 6, 14);

    private static byte[] mnbAnswer(String days) {
        String inner = "<MNBExchangeRates>" + days + "</MNBExchangeRates>";
        return ("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>"
                + "<GetExchangeRatesResponse xmlns=\"http://www.mnb.hu/webservices/\"><GetExchangeRatesResult>"
                + inner.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                + "</GetExchangeRatesResult></GetExchangeRatesResponse></s:Body></s:Envelope>")
                .getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void theBankAnswerGivesTheLastRatePublishedByThatDay() throws IOException {
        byte[] answer = mnbAnswer("<Day date=\"2026-06-15\"><Rate unit=\"1\" curr=\"EUR\">360,00</Rate></Day>"
                + "<Day date=\"2026-06-11\"><Rate unit=\"1\" curr=\"EUR\">351,10</Rate></Day>"
                + "<Day date=\"2026-06-12\"><Rate unit=\"1\" curr=\"EUR\">352,82</Rate>"
                + "<Rate unit=\"100\" curr=\"JPY\">190,37</Rate></Day>");

        ExchangeRates.Rate eur = MnbRateSource.parse(answer, "EUR", SUNDAY).orElseThrow();
        assertEquals(new BigDecimal("352.82"), eur.forints());
        assertEquals(LocalDate.of(2026, 6, 12), eur.date());
        assertEquals(new BigDecimal("1.9037"), MnbRateSource.parse(answer, "JPY", SUNDAY).orElseThrow().forints());
        assertEquals(Optional.empty(), MnbRateSource.parse(answer, "USD", SUNDAY));
        assertThrows(IOException.class,
                () -> MnbRateSource.parse("<oops/>".getBytes(StandardCharsets.UTF_8), "EUR", SUNDAY));
    }

    @Test
    void withoutARateTheFailureOffersTheLastOneFetched(@TempDir Path tempDir) {
        AppContext ctx = context(tempDir);
        boolean[] bankIsDown = {false};
        ExchangeRates rates = new ExchangeRates((currency, date) -> {
            if (bankIsDown[0]) {
                throw new IOException("down");
            }
            return Optional.of(new ExchangeRates.Rate(new BigDecimal("352.82"), date));
        }, ctx.getSettingsDao());

        assertEquals(BigDecimal.ONE, rates.forInvoice("HUF", SUNDAY, null));
        bankIsDown[0] = true;
        assertEquals(Optional.empty(), assertThrows(ExchangeRates.Unavailable.class,
                () -> rates.forInvoice("EUR", SUNDAY, null)).lastFetched());

        bankIsDown[0] = false;
        assertEquals(new BigDecimal("352.82"), rates.forInvoice("EUR", SUNDAY, null));
        bankIsDown[0] = true;
        ExchangeRates.Unavailable missing = assertThrows(ExchangeRates.Unavailable.class,
                () -> rates.forInvoice("EUR", SUNDAY.plusDays(1), null));
        assertEquals(new ExchangeRates.Rate(new BigDecimal("352.82"), SUNDAY), missing.lastFetched().orElseThrow());

        assertEquals(0, new BigDecimal("361.5").compareTo(rates.forInvoice("EUR", SUNDAY, new BigDecimal("361.5"))));
        assertThrows(IllegalArgumentException.class, () -> rates.forInvoice("EUR", SUNDAY, BigDecimal.ZERO));
    }

    @Test
    void invoicesRecordTheBankRateOrTheChosenOne(@TempDir Path tempDir) throws IOException {
        String before = System.getProperty("rewear.fx.fixed");
        System.setProperty("rewear.fx.fixed", "352.82");
        try {
            AppContext ctx = context(tempDir);
            assertEquals(new BigDecimal("352.82"), manual(ctx, "EUR", null).exchangeRate());
            assertEquals(new BigDecimal("361.50"), manual(ctx, "EUR", new BigDecimal("361.5")).exchangeRate());
            assertEquals(new BigDecimal("1.00"), manual(ctx, "HUF", null).exchangeRate());
        } finally {
            if (before == null) {
                System.clearProperty("rewear.fx.fixed");
            } else {
                System.setProperty("rewear.fx.fixed", before);
            }
        }
    }

    private static Invoice manual(AppContext ctx, String currency, BigDecimal chosen) throws IOException {
        long userId = ctx.getSession().requireCurrentUser().id();
        var tax = ctx.getFinanceConfigDao().findTaxTypes(true).get(0);
        var entry = new InvoiceService.ManualEntry(InvoiceDirection.INCOMING, InvoiceCategory.values()[0], "",
                new InvoiceService.ManualPartner(null, "Rate Test Supplier", "", "", "", "HU", false),
                List.of(), BigDecimal.TEN, tax, CurrencyCode.valueOf(currency).name(), SUNDAY, SUNDAY.plusDays(14),
                InvoiceStatus.ISSUED, userId, null);
        return ctx.getInvoiceService().saveManualEntry(entry, ctx.getReceiptVaultService(), chosen);
    }

    private static AppContext context(Path tempDir) {
        AppContext ctx = new AppContext(new DatabaseManager(tempDir.resolve("fx.db")),
                new AppPreferences(tempDir.resolve("app.properties")), new I18nManager());
        ctx.getAuthService().login("admin", "admin123".toCharArray());
        return ctx;
    }
}
