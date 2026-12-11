package hu.due.rewear.model;

import java.math.BigDecimal;

/** A street container for used textiles, and the driver who looks after it. */
public record CollectionContainer(
        long id,
        String code,
        String address,
        /** Both are present or both absent. */
        BigDecimal latitude,
        BigDecimal longitude,
        Long driverId,
        String driverName,
        boolean active,
        String note
) { }
