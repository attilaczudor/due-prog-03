package hu.due.rewear.service;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.DaoException;
import hu.due.rewear.dao.InvoiceDao;
import hu.due.rewear.dao.VatCheckDao;
import hu.due.rewear.model.EuVatNumber;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.VatCheck;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The goods sold tax-free to businesses in other EU countries in one month: the data of the A60 recapitulative
 * statement. It prepares the figures; filing them stays with whoever files the VAT returns.
 */
public final class A60Service {

    /** One invoice or credit note that belongs in the month. */
    public record Entry(
            /** With its country prefix, or empty when the invoice carries no usable number. */
            String vatNumber,
            String partnerName,
            String invoiceNumber,
            LocalDate issueDate,
            /** The day that puts it in a month: issue, but no later than the 15th after the supply. */
            LocalDate taxDate,
            String currency,
            BigDecimal amount,
            BigDecimal rate,
            BigDecimal forints,
            /** The invoice a credit note reverses, with its month; empty on an ordinary invoice. */
            String reverses,
            /** The newest register answer for the number, or {@code null} if it was never asked. */
            VatCheck check
    ) { }

    public record Buyer(String vatNumber, String partnerName, int documents, BigDecimal forints, VatCheck check) { }

    public record Report(YearMonth month, List<Entry> entries, List<Buyer> buyers, BigDecimal forints) { }

    private final DatabaseManager db;
    private final InvoiceDao invoices;
    private final VatCheckDao checks;

    public A60Service(DatabaseManager db, InvoiceDao invoices, VatCheckDao checks) {
        this.db = db;
        this.invoices = invoices;
        this.checks = checks;
    }

    public Report report(YearMonth month) {
        List<Invoice> all = invoices.findAll();
        Map<String, VatCheck> latest = checks.latestByNumber();
        List<Entry> entries = new ArrayList<>();
        try (Connection conn = db.getConnection()) {
            Set<String> codes = intraEuTaxCodes(conn);
            Map<Long, Invoice> byId = new LinkedHashMap<>();
            all.forEach(invoice -> byId.put(invoice.id(), invoice));
            for (Invoice document : all) {
                boolean credit = document.category() == InvoiceCategory.CREDIT_NOTE;
                Invoice sale = document;
                if (credit) {
                    Long originalId = invoices.findCreditForInvoiceId(conn, document.id());
                    sale = originalId == null ? null : byId.get(originalId);
                }
                if (sale == null || !isSale(conn, sale, codes)) {
                    continue;
                }
                LocalDate taxDate = credit ? document.issueDate() : taxDate(conn, sale);
                if (!YearMonth.from(taxDate).equals(month)) {
                    continue;
                }
                entries.add(entry(conn, document, sale, credit, taxDate, latest));
            }
        } catch (SQLException e) {
            throw new DaoException("Failed to gather the EU sales of " + month, e);
        }
        entries.sort(Comparator.comparing(Entry::vatNumber).thenComparing(Entry::taxDate)
                .thenComparing(Entry::invoiceNumber));
        return new Report(month, List.copyOf(entries), buyers(entries),
                entries.stream().map(Entry::forints).reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    /**
     * A tax-free goods sale to another EU country that was really issued. A prepayment is left out: for these
     * supplies money received in advance creates no tax point, and the final invoice carries the whole sale.
     */
    private boolean isSale(Connection conn, Invoice invoice, Set<String> codes) throws SQLException {
        if (invoice.direction() != InvoiceDirection.OUTGOING
                || invoice.category() == InvoiceCategory.CREDIT_NOTE
                || invoice.category() == InvoiceCategory.ADVANCE_PAYMENT
                || !codes.contains(invoice.effectiveTaxTypeCode())
                || invoice.status() == InvoiceStatus.DRAFT) {
            return false;
        }
        return invoice.status() != InvoiceStatus.CANCELLED || !cancelledAsDraft(conn, invoice.id());
    }

    private static boolean cancelledAsDraft(Connection conn, long invoiceId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM invoice_events WHERE invoice_id = ? AND event_type = 'CREDIT_NOTE_ISSUED' "
                        + "AND from_status = 'DRAFT'")) {
            ps.setLong(1, invoiceId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static Set<String> intraEuTaxCodes(Connection conn) throws SQLException {
        Set<String> codes = new HashSet<>();
        codes.add("EU-0");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT code FROM tax_types WHERE nav_vat_exemption_case = 'KBAET'");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                codes.add(rs.getString(1));
            }
        }
        return codes;
    }

    private LocalDate taxDate(Connection conn, Invoice sale) throws SQLException {
        LocalDate latestAllowed = invoices.supplyDate(conn, sale).plusMonths(1).withDayOfMonth(15);
        return sale.issueDate().isAfter(latestAllowed) ? latestAllowed : sale.issueDate();
    }

    private Entry entry(Connection conn, Invoice document, Invoice sale, boolean credit, LocalDate taxDate,
                        Map<String, VatCheck> latest) throws SQLException {
        // The final invoice took prepayments off its total; the supply is worth the amount before that.
        BigDecimal amount = sale.netAmount();
        Set<Long> deductions = invoices.findAdvanceDeductions(conn, sale.id()).keySet();
        if (!deductions.isEmpty()) {
            for (var item : invoices.findItemsByInvoiceId(conn, sale.id())) {
                if (deductions.contains(item.id())) {
                    amount = amount.subtract(item.lineNet());
                }
            }
        }
        if (credit) {
            amount = amount.negate();
        }
        String currency = sale.effectiveCurrencyCode();
        BigDecimal rate = "HUF".equalsIgnoreCase(currency) ? BigDecimal.ONE : sale.exchangeRate();
        String number = EuVatNumber.parse(document.partnerTaxNumber(), null).map(EuVatNumber::full).orElse("");
        String reverses = credit
                ? sale.invoiceNumber() + " (" + YearMonth.from(taxDate(conn, sale)) + ")"
                : "";
        return new Entry(number, document.partnerName(), document.invoiceNumber(), document.issueDate(), taxDate,
                currency, amount, rate, amount.multiply(rate), reverses, latest.get(number));
    }

    private static List<Buyer> buyers(List<Entry> entries) {
        Map<String, Buyer> byBuyer = new LinkedHashMap<>();
        for (Entry entry : entries) {
            // Without a number there is nothing to join two partners on but their names.
            String key = entry.vatNumber().isEmpty() ? "|" + entry.partnerName() : entry.vatNumber();
            byBuyer.merge(key,
                    new Buyer(entry.vatNumber(), entry.partnerName(), 1, entry.forints(), entry.check()),
                    (sum, next) -> new Buyer(sum.vatNumber(), sum.partnerName(), sum.documents() + 1,
                            sum.forints().add(next.forints()), sum.check()));
        }
        return List.copyOf(byBuyer.values());
    }
}
