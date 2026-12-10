package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.CurrencyCode;
import hu.due.rewear.model.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests and architectural guard for unified localized UI date/number parsing (audit finding C32). */
class UiParseTest {

    @TempDir
    Path tempDir;

    private static I18nManager freshI18n(String language) {
        I18nManager i18n = new I18nManager();
        i18n.setLanguage(language);
        return i18n;
    }

    @Test
    void datesAcceptIsoHungarianDottedAndSlashFormatsAndRejectInvalidDatesInBothLanguages() {
        I18nManager en = freshI18n("en");
        I18nManager hu = freshI18n("hu");

        assertEquals(LocalDate.of(2026, 11, 26), UiParse.date("2026-11-26", en));
        assertEquals(LocalDate.of(2026, 11, 26), UiParse.date("2026.11.26.", en));
        assertEquals(LocalDate.of(2026, 11, 26), UiParse.date("2026.11.26", en));
        assertEquals(LocalDate.of(2026, 11, 26), UiParse.date("2026. 11. 26.", en));
        assertEquals(LocalDate.of(2026, 11, 26), UiParse.date("2026/11/26", en));
        assertEquals(LocalDate.of(2026, 1, 5), UiParse.date("\u00A02026-1-5\u202F", hu));
        assertEquals(LocalDate.of(2026, 11, 26), UiParse.date(new JTextField(" 2026.11.26. "), hu));

        assertNull(UiParse.optionalDate((String) null, en));
        assertNull(UiParse.optionalDate("", en));
        assertNull(UiParse.optionalDate(" \u00A0 \u202F ", hu));
        assertEquals(LocalDate.of(2026, 11, 26), UiParse.optionalDate("2026.11.26.", hu));

        for (String bad : List.of("", "  ", "2026-02-30", "2026.11.26..", "26-11-2026", "not-a-date")) {
            IllegalArgumentException exEn = assertThrows(IllegalArgumentException.class,
                    () -> UiParse.date(bad, en), "Expected rejection for: " + bad);
            assertEquals(en.t("validation.date_invalid"), exEn.getMessage());

            IllegalArgumentException exHu = assertThrows(IllegalArgumentException.class,
                    () -> UiParse.date(bad, hu), "Expected rejection in HU for: " + bad);
            assertEquals(hu.t("validation.date_invalid"), exHu.getMessage());
        }
    }

    @Test
    void dateTimesAcceptIsoAndHungarianDottedFormatsAndRejectInvalidInputs() {
        I18nManager en = freshI18n("en");
        I18nManager hu = freshI18n("hu");

        assertEquals(LocalDateTime.of(2026, 11, 26, 14, 5), UiParse.dateTime("2026-11-26 14:05", en));
        assertEquals(LocalDateTime.of(2026, 11, 26, 14, 5), UiParse.dateTime("2026-11-26T14:05", en));
        assertEquals(LocalDateTime.of(2026, 11, 26, 14, 5, 30), UiParse.dateTime("2026-11-26 14:05:30", en));
        assertEquals(LocalDateTime.of(2026, 11, 26, 14, 5), UiParse.dateTime("2026.11.26. 14:05", hu));
        assertEquals(LocalDateTime.of(2026, 11, 26, 14, 5), UiParse.dateTime("2026. 11. 26. 14:05", hu));
        assertEquals(LocalDateTime.of(2026, 11, 26, 8, 30), UiParse.dateTime("2026/11/26 08:30", hu));

        for (String bad : List.of("", "2026-11-26", "2026-11-26 25:00", "2026-02-30 14:05", "bad")) {
            IllegalArgumentException exEn = assertThrows(IllegalArgumentException.class,
                    () -> UiParse.dateTime(bad, en), "Expected rejection for: " + bad);
            assertEquals(en.t("validation.datetime_invalid"), exEn.getMessage());

            IllegalArgumentException exHu = assertThrows(IllegalArgumentException.class,
                    () -> UiParse.dateTime(bad, hu), "Expected rejection in HU for: " + bad);
            assertEquals(hu.t("validation.datetime_invalid"), exHu.getMessage());
        }
    }

    @Test
    void decimalsAcceptEuropeanUsAndSpaceGroupedFormatsAndRejectMalformedStrings() {
        I18nManager en = freshI18n("en");
        I18nManager hu = freshI18n("hu");

        record Sample(String raw, BigDecimal expected) {}
        List<Sample> valid = List.of(
                new Sample("12.50", new BigDecimal("12.50")),
                new Sample("12,50", new BigDecimal("12.50")),
                new Sample("1 250,50", new BigDecimal("1250.50")),
                new Sample("1\u00A0250,50", new BigDecimal("1250.50")),
                new Sample("1\u202F250,50", new BigDecimal("1250.50")),
                new Sample("1.250,50", new BigDecimal("1250.50")),
                new Sample("1,250.50", new BigDecimal("1250.50")),
                new Sample("1.250.000", new BigDecimal("1250000")),
                new Sample("1,250,000", new BigDecimal("1250000")),
                new Sample("1.250", new BigDecimal("1.250")),
                new Sample("\u221245,5", new BigDecimal("-45.5"))
        );

        for (Sample sample : valid) {
            assertEquals(0, sample.expected().compareTo(UiParse.decimal(sample.raw(), en)),
                    "UiParse.decimal mismatch for " + sample.raw());
            assertEquals(0, sample.expected().compareTo(CurrencyCode.parseAmount(sample.raw())),
                    "CurrencyCode.parseAmount mismatch for " + sample.raw());
        }

        assertNull(UiParse.optionalDecimal((String) null, en));
        assertNull(UiParse.optionalDecimal("", en));
        assertNull(UiParse.optionalDecimal(" \u00A0 \u202F ", hu));
        assertEquals(0, new BigDecimal("12.5").compareTo(UiParse.optionalDecimal("12,5", hu)));

        for (String bad : List.of("", " ", "1.25,50", "12,34,56", "12.", "12,", "abc", "1e5")) {
            IllegalArgumentException exEn = assertThrows(IllegalArgumentException.class,
                    () -> UiParse.decimal(bad, en), "Expected rejection for: " + bad);
            assertEquals(en.t("validation.decimal_invalid"), exEn.getMessage());

            IllegalArgumentException exHu = assertThrows(IllegalArgumentException.class,
                    () -> UiParse.decimal(bad, hu), "Expected rejection in HU for: " + bad);
            assertEquals(hu.t("validation.decimal_invalid"), exHu.getMessage());

            assertThrows(IllegalArgumentException.class,
                    () -> CurrencyCode.parseAmount(bad), "CurrencyCode.parseAmount should reject: " + bad);
        }
    }

    @Test
    void wholeLongAcceptsSpaceNbspAndGroupedThousandsAndRejectsFractions() {
        I18nManager en = freshI18n("en");
        I18nManager hu = freshI18n("hu");

        assertEquals(185000L, UiParse.wholeLong("185 000", en));
        assertEquals(185000L, UiParse.wholeLong("185\u00A0000", hu));
        assertEquals(185000L, UiParse.wholeLong("185\u202F000", hu));
        assertEquals(185000L, UiParse.wholeLong("185.000", hu));
        assertEquals(185000L, UiParse.wholeLong("185,000", en));
        assertEquals(0L, UiParse.wholeLong("0", en));
        assertEquals(-1500L, UiParse.wholeLong("\u22121 500", hu));

        for (String bad : List.of("", " ", "185.50", "185,5", "185.5000", "abc", "99999999999999999999999")) {
            IllegalArgumentException exEn = assertThrows(IllegalArgumentException.class,
                    () -> UiParse.wholeLong(bad, en), "Expected rejection for: " + bad);
            assertEquals(en.t("validation.integer_invalid"), exEn.getMessage());

            IllegalArgumentException exHu = assertThrows(IllegalArgumentException.class,
                    () -> UiParse.wholeLong(bad, hu), "Expected rejection in HU for: " + bad);
            assertEquals(hu.t("validation.integer_invalid"), exHu.getMessage());
        }
    }

    @Test
    void handoverViewAcceptsHungarianDottedDateAndShowsLocalizedWarningForInvalidDate() throws Exception {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("hu");
        try {
            AppContext ctx = new AppContext(
                    new DatabaseManager(tempDir.resolve("ui-parse.db")),
                    new AppPreferences(tempDir.resolve("app.properties")),
                    i18n);
            i18n.setLanguage("hu");
            assertEquals("hu", i18n.getActiveLanguage());
            User manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
            ctx.getSession().login(manager);

            var handoverRef = new AtomicReference<HandoverView>();
            SwingUtilities.invokeAndWait(() -> {
                HandoverView handover = new HandoverView(ctx);
                handoverRef.set(handover);
                handover.pinShiftForTest("2026.11.26.", "MORNING");
                handover.refreshData();
            });
            AsyncUiRunner.awaitPending();
            SwingUtilities.invokeAndWait(() -> {
                HandoverView handover = handoverRef.get();
                assertTrue(handover.feedbackText().isBlank(),
                        "Hungarian dotted date should not trigger a warning: " + handover.feedbackText());

                handover.pinShiftForTest("nem-datum", "MORNING");
                handover.refreshData();
                assertTrue(handover.feedbackText().contains(i18n.t("validation.date_invalid")),
                        "Expected localized date warning, got: " + handover.feedbackText());
                assertTrue(handover.feedbackText().contains("Érvényes dátumot adjon meg"),
                        "Expected Hungarian validation message, got: " + handover.feedbackText());
            });
        } finally {
            AsyncUiRunner.awaitPending();
            i18n.loadBundledDefault();
            i18n.setLanguage("en");
        }
    }

    @Test
    void noUiSourceUsesRawDateOrDecimalParsing() throws IOException {
        Path uiDir = Path.of("src/main/java/hu/due/rewear/ui");
        assertTrue(Files.isDirectory(uiDir), "Expected UI source directory at " + uiDir);

        Set<String> exemptFiles = Set.of("UiParse.java", "TableSorting.java");
        List<String> violations = new ArrayList<>();

        try (var files = Files.list(uiDir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String name = file.getFileName().toString();
                if (exemptFiles.contains(name)) {
                    continue;
                }
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    String trimmed = line.trim();
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                        continue;
                    }
                    if (trimmed.contains("LocalDate.parse(")) {
                        violations.add(name + ":" + (i + 1) + " raw LocalDate.parse");
                    }
                    if (trimmed.contains("LocalDateTime.parse(")) {
                        violations.add(name + ":" + (i + 1) + " raw LocalDateTime.parse");
                    }
                    if (trimmed.contains("new BigDecimal(") && trimmed.contains(".replace(',', '.')")) {
                        violations.add(name + ":" + (i + 1) + " raw comma-replace BigDecimal");
                    }
                    if (!"MainFrame.java".equals(name) && trimmed.contains("Long.parseLong(")) {
                        violations.add(name + ":" + (i + 1) + " raw Long.parseLong");
                    }
                }
            }
        }

        assertEquals(List.of(), violations,
                "UI user input must parse via UiParse rather than raw Java parsers: " + violations);
    }
}
