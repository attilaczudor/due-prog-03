package hu.due.rewear.model;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * One van's round on one day: the driver, the van, the state it is in, and (once it is back) when it left and
 * returned and how far it went. {@code stops} and {@code marked} summarise its stops for the list.
 */
public record CollectionRun(
        long id,
        LocalDate day,
        long driverId,
        String driverName,
        long vanId,
        String vanPlate,
        int vanPayloadKg,
        RunState state,
        LocalDateTime departedAt,
        LocalDateTime returnedAt,
        BigDecimal distanceKm,
        String note,
        int stops,
        int marked
) { }
