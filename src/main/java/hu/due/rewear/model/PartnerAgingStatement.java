package hu.due.rewear.model;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Multi-currency Partner Statement &amp; 30/60/90-day Aging Summary computed natively per currency
 * (no forced FX conversion). What the partner owes us and what we owe the partner are never added together.
 * Tracks billed, paid, current (not yet due), and overdue aging buckets.
 */
public record PartnerAgingStatement(
        Customer partner,
        LocalDate asOfDate,
        Map<String, CurrencyAging> receivables,
        Map<String, CurrencyAging> payables
) {
    public PartnerAgingStatement {
        receivables = copy(receivables);
        payables = copy(payables);
    }

    private static Map<String, CurrencyAging> copy(Map<String, CurrencyAging> source) {
        return source == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    /** Per-currency aging buckets for a single business partner. */
    public record CurrencyAging(
            String currency,
            int decimalPlaces,
            BigDecimal totalBilled,
            BigDecimal totalPaid,
            BigDecimal currentNotDue,
            BigDecimal overdue1to30,
            BigDecimal overdue31to60,
            BigDecimal overdue60Plus,
            BigDecimal totalOpen,
            int openInvoiceCount
    ) {
    }
}
