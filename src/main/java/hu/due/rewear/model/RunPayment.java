package hu.due.rewear.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Money handed over for material at a stop: the exact amount, its currency, who was paid and the receipt. A
 * payment is never edited; a correction is a new entry.
 */
public record RunPayment(
        long id,
        long stopId,
        String containerCode,
        BigDecimal amount,
        String currency,
        String paidTo,
        String receiptNumber,
        LocalDateTime createdAt
) { }
