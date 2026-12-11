package hu.due.rewear.service;

import hu.due.rewear.i18n.CsvTranslationLoader;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.StockMovement;
import hu.due.rewear.model.VatCheck;

import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Stream;

/**
 * Exports inventory tables and stock movement audit logs to Excel-friendly UTF-8 CSV (with BOM).
 */
public final class CsvExportService {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final I18nManager i18n;

    public CsvExportService(I18nManager i18n) {
        this.i18n = i18n;
    }

    public void exportPackages(List<InventoryPackage> packages, Path targetPath) throws IOException {
        if (targetPath.getParent() != null) {
            Files.createDirectories(targetPath.getParent());
        }
        String lang = i18n.getActiveLanguage();
        try (BufferedWriter w = Files.newBufferedWriter(targetPath, StandardCharsets.UTF_8)) {
            // UTF-8 BOM ensures Excel opens Hungarian accented text cleanly
            w.write('\uFEFF');
            writeRow(w, List.of(
                    "QR Code", "Target Code", "Target", "Type Code", "Garment Type",
                    "Quality Code", "Quality Grade", "Package Code", "Package Type",
                    "Weight (kg)", "Location", "Status", "Created By", "Created At", "Notes"
            ));
            for (InventoryPackage p : packages) {
                writeRow(w, List.of(
                        p.qrCode(),
                        p.targetGroupCode(),
                        p.localizedTargetGroup(lang),
                        p.garmentTypeCode(),
                        p.localizedGarmentType(lang),
                        p.qualityGradeCode(),
                        p.localizedQualityGrade(lang),
                        p.packageTypeCode(),
                        p.localizedPackageType(lang),
                        p.weightKg().stripTrailingZeros().toPlainString(),
                        p.locationCode(),
                        i18n.t("status.package." + p.status().name()),
                        p.createdByFullName(),
                        p.createdAt() != null ? DT_FMT.format(p.createdAt()) : "",
                        p.notes() != null ? p.notes() : ""
                ));
            }
        }
    }

    public void exportStockMovements(List<StockMovement> movements, Path targetPath) throws IOException {
        if (targetPath.getParent() != null) {
            Files.createDirectories(targetPath.getParent());
        }
        try (BufferedWriter w = Files.newBufferedWriter(targetPath, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            writeRow(w, List.of(
                    "ID", "Timestamp", "QR Code", "Movement Type",
                    "From Location", "To Location", "Operator", "Note"
            ));
            for (StockMovement m : movements) {
                writeRow(w, List.of(
                        Long.toString(m.id()),
                        m.createdAt() != null ? DT_FMT.format(m.createdAt()) : "",
                        m.packageQrCode(),
                        i18n.t("movement." + m.movementType().name()),
                        m.fromLocationCode() != null ? m.fromLocationCode() : "",
                        m.toLocationCode() != null ? m.toLocationCode() : "",
                        m.userFullName() + " (" + m.username() + ")",
                        m.note() != null ? m.note() : ""
                ));
            }
        }
    }

    public void exportInvoices(List<Invoice> invoices, Path targetPath) throws IOException {
        if (targetPath.getParent() != null) {
            Files.createDirectories(targetPath.getParent());
        }
        try (BufferedWriter w = Files.newBufferedWriter(targetPath, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            writeRow(w, List.of(
                    "Invoice Number", "Direction", "Category", "Order Ref", "Partner",
                    "Tax Number", "Status", "Issue Date", "Due Date", "Paid Date",
                    "Currency", "Tax Type", "Net", "VAT %", "VAT", "Gross"
            ));
            for (Invoice inv : invoices) {
                String cur = inv.effectiveCurrencyCode();
                int dec = inv.currencyDecimals();
                writeRow(w, List.of(
                        inv.invoiceNumber(),
                        i18n.t("invoice.direction." + inv.direction().name()),
                        i18n.t("invoice.category." + inv.category().name()),
                        inv.orderNumber() != null ? inv.orderNumber() : "",
                        inv.partnerName(),
                        inv.partnerTaxNumber() != null ? inv.partnerTaxNumber() : "",
                        i18n.t("status.invoice." + inv.status().name()),
                        inv.issueDate() != null ? inv.issueDate().toString() : "",
                        inv.dueDate() != null ? inv.dueDate().toString() : "",
                        inv.paidDate() != null ? inv.paidDate().toString() : "",
                        cur,
                        inv.effectiveTaxTypeCode(),
                        hu.due.rewear.model.CurrencyDef.roundForScale(inv.netAmount(),
                                hu.due.rewear.model.CurrencyDef.shownPlaces(inv.netAmount(), dec)).toPlainString(),
                        inv.vatRate().toPlainString(),
                        hu.due.rewear.model.CurrencyDef.roundForScale(inv.vatAmount(),
                                hu.due.rewear.model.CurrencyDef.shownPlaces(inv.vatAmount(), dec)).toPlainString(),
                        hu.due.rewear.model.CurrencyDef.roundForScale(inv.grossAmount(),
                                hu.due.rewear.model.CurrencyDef.shownPlaces(inv.grossAmount(), dec)).toPlainString()
                ));
            }
        }
    }

    /** The A60 data, one line per invoice or credit note so it can be traced back to the documents. */
    public void exportA60(A60Service.Report report, Path target) throws IOException {
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        try (BufferedWriter w = Files.newBufferedWriter(target, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            writeRow(w, Stream.of("a60.month", "a60.vat_number", "a60.partner", "a60.invoice", "a60.issue_date",
                            "a60.tax_date", "currency.label", "a60.amount", "a60.rate", "a60.forints",
                            "a60.reverses", "a60.check")
                    .map(i18n::t).toList());
            for (A60Service.Entry entry : report.entries()) {
                writeRow(w, List.of(report.month().toString(), entry.vatNumber(), entry.partnerName(),
                        entry.invoiceNumber(), entry.issueDate().toString(), entry.taxDate().toString(),
                        entry.currency(), plain(entry.amount()), plain(entry.rate()), plain(entry.forints()),
                        entry.reverses(), describe(entry.check())));
            }
        }
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /** What the register last said about a number, in the user's language. */
    public String describe(VatCheck check) {
        if (check == null) {
            return i18n.t("vat.check.never");
        }
        return i18n.t(check.valid() ? "vat.check.valid" : "vat.check.invalid",
                check.checkedAt().toLocalDate().toString());
    }

    /**
     * Keeps a cell a cell when the file is opened in a spreadsheet. Text that begins with {@code = + - @}, a
     * tab or a carriage return is read as a formula, and some of the exported text is typed by people on the
     * floor: a package note of {@code =HYPERLINK(...)} would run when a manager opened the inventory export.
     * A leading apostrophe makes it plain text. Numbers, negative ones included, are left as numbers.
     */
    static String neutralise(String cell) {
        if (cell == null || cell.isEmpty()) {
            return cell;
        }
        char first = cell.charAt(0);
        boolean risky = first == '=' || first == '@' || first == '\t' || first == '\r'
                || ((first == '+' || first == '-') && !cell.matches("[+-]?\\d+([.,]\\d+)?"));
        return risky ? "'" + cell : cell;
    }

    private static void writeRow(BufferedWriter w, List<String> cells) throws IOException {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                w.write(',');
            }
            w.write(CsvTranslationLoader.escapeCsvField(neutralise(cells.get(i))));
        }
        w.newLine();
    }
}
