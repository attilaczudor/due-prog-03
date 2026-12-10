package hu.due.rewear.ui;

import hu.due.rewear.dao.DaoException;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.OrderStatus;
import hu.due.rewear.service.InvoiceLifecycle;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests and architectural guards for localized UI error rendering via {@link UserFacingException} and
 * {@link UiErrors} (audit finding C28).
 */
class UiErrorsTest {

    private static final Pattern RAW_UI_ENGLISH_THROW = Pattern.compile(
            "throw\\s+new\\s+(?:IllegalArgumentException|IllegalStateException|SecurityException|IOException)\\s*\\(\\s*\"");

    private static I18nManager manager(String lang) {
        I18nManager i18n = new I18nManager();
        i18n.setLanguage(lang);
        return i18n;
    }

    @Test
    void userFacingFactoriesPreserveStandardJavaTypesAndTranslateNestedKeys() {
        I18nManager en = manager("en");
        I18nManager hu = manager("hu");

        IllegalArgumentException input = UserFacingException.invalidInput(
                "error.order.quantity_range", "Enter a package quantity from 1 to 10000.");
        assertEquals("Enter a package quantity from 1 to 10000.", input.getMessage());
        assertEquals(en.t("error.order.quantity_range"), UiErrors.format(input, en));
        assertEquals(hu.t("error.order.quantity_range"), UiErrors.format(input, hu));

        IllegalStateException state = UserFacingException.invalidState(
                "error.order.cannot_modify_status",
                "Cannot modify order in status: SHIPPED",
                UserFacingException.key("status.order." + OrderStatus.SHIPPED.name()));
        assertEquals("Cannot modify order in status: SHIPPED", state.getMessage());
        assertTrue(UiErrors.format(state, en).contains(en.t("status.order.SHIPPED")));
        assertTrue(UiErrors.format(state, hu).contains(hu.t("status.order.SHIPPED")));
        assertFalse(UiErrors.format(state, hu).contains("SHIPPED"));

        SecurityException denied = UserFacingException.accessDenied("error.access_denied", "No access");
        assertInstanceOf(SecurityException.class, denied);
        assertEquals(hu.t("error.access_denied"), UiErrors.format(denied, hu));

        IOException io = UserFacingException.io("error.backup.damaged", "Damaged backup");
        assertInstanceOf(IOException.class, io);
        assertEquals(hu.t("error.backup.damaged"), UiErrors.format(io, hu));
    }

    @Test
    void issuedInvoiceBackToDraftRendersPureHungarianUnderC28Scenario() {
        I18nManager hu = manager("hu");
        Invoice issued = new Invoice(
                1L, "INV-2026-0042", InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES,
                null, null, 1L, "Danube Textiles Kft.", "12345678-2-42", "Budapest", "buyer@example.com",
                InvoiceStatus.ISSUED, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 15), null,
                new BigDecimal("100.00"), new BigDecimal("27.00"), "HU-27",
                new BigDecimal("27.00"), new BigDecimal("127.00"), "EUR", new BigDecimal("400.00"),
                null, 1L, "manager", LocalDateTime.of(2026, 12, 1, 9, 0));

        IllegalStateException refusal = assertThrows(IllegalStateException.class,
                () -> InvoiceLifecycle.require(issued, InvoiceStatus.DRAFT, false));

        String rendered = UiErrors.format(refusal, hu);
        assertTrue(rendered.contains("INV-2026-0042"), rendered);
        assertTrue(rendered.contains("piszkozatba"), rendered);
        assertTrue(rendered.contains("jóváíró számlát"), rendered);
        assertFalse(rendered.toLowerCase(java.util.Locale.ROOT).contains("draft"), rendered);
        assertFalse(rendered.toLowerCase(java.util.Locale.ROOT).contains("credit note"), rendered);
    }

    @Test
    void unexpectedExceptionsNeverLeakRawInternalMessagesToTheUi() {
        I18nManager en = manager("en");
        I18nManager hu = manager("hu");

        DaoException daoFailure = new DaoException("Failed to update user email: 42 (SQLITE_BUSY)");
        assertEquals(en.t("common.unexpected_error"), UiErrors.format(daoFailure, en));
        assertEquals(hu.t("common.unexpected_error"), UiErrors.format(daoFailure, hu));
        assertFalse(UiErrors.format(daoFailure, hu).contains("SQLITE_BUSY"));

        RuntimeException rawRuntime = new IllegalStateException("Raw English exception text");
        assertEquals(hu.t("common.unexpected_error"), UiErrors.format(rawRuntime, hu));
        assertFalse(UiErrors.format(rawRuntime, hu).contains("Raw English"));

        SecurityException rawSecurity = new SecurityException("Raw security detail");
        assertEquals(hu.t("error.access_denied"), UiErrors.format(rawSecurity, hu));
        assertFalse(UiErrors.format(rawSecurity, hu).contains("Raw security"));

        assertEquals(hu.t("profile.error.image"), UiErrors.format(new IOException("/tmp/secret.png"), hu, "profile.error.image"));
    }

    @Test
    void unwrapsAsyncAndUncheckedIoWrappersAndDetectsUniqueConstraints() {
        I18nManager hu = manager("hu");
        ExecutionException wrapped = new ExecutionException(
                UserFacingException.io("error.backup.damaged", "Backup file is damaged."));
        assertEquals(hu.t("error.backup.damaged"), UiErrors.format(wrapped, hu));

        UncheckedIOException wrappedIo = new UncheckedIOException(
                UserFacingException.io("error.image_unreadable", "Unsupported or unreadable image format."));
        assertEquals(hu.t("error.image_unreadable"), UiErrors.format(wrappedIo, hu));

        assertTrue(UiErrors.isUniqueConstraint(new RuntimeException(new Exception("SQLITE_CONSTRAINT_UNIQUE"))));
        assertFalse(UiErrors.isUniqueConstraint(new RuntimeException("plain error")));
    }

    @Test
    void noUiSourceCallsRawGetMessageOrThrowsRawEnglishLiterals() throws IOException {
        Path uiDir = Path.of("src/main/java/hu/due/rewear/ui");
        assertTrue(Files.isDirectory(uiDir), "Expected UI source directory at " + uiDir);

        List<String> violations = new ArrayList<>();
        try (var files = Files.list(uiDir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String name = file.getFileName().toString();
                if ("UiErrors.java".equals(name)) {
                    continue;
                }
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String trimmed = lines.get(i).trim();
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                        continue;
                    }
                    if (trimmed.contains(".getMessage()")) {
                        violations.add(name + ":" + (i + 1) + " raw .getMessage(): " + trimmed);
                    }
                    if (RAW_UI_ENGLISH_THROW.matcher(trimmed).find()) {
                        violations.add(name + ":" + (i + 1) + " raw English throw: " + trimmed);
                    }
                }
            }
        }

        assertEquals(List.of(), violations,
                "UI classes must route exceptions through UiErrors and UserFacingException rather than raw getMessage() or English throws:\n"
                        + String.join("\n", violations));
    }
}
