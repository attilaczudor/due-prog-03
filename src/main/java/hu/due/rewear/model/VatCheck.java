package hu.due.rewear.model;

import java.time.LocalDateTime;

/** One answer of the EU's VAT register, kept as the evidence that the number was asked about. */
public record VatCheck(
        long id,
        Long customerId,
        String vatNumber,
        boolean valid,
        /** The register's reference for this question; absent when it gave none. */
        String consultationNumber,
        String registeredName,
        String registeredAddress,
        LocalDateTime checkedAt
) { }
