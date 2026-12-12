package hu.due.rewear.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** One container on a run, in its walking order, with what the driver found there once it is marked. */
public record CollectionStop(
        long id,
        long runId,
        long containerId,
        String containerCode,
        String address,
        BigDecimal latitude,
        BigDecimal longitude,
        int order,
        StopOutcome outcome,
        Integer bags,
        LocalDateTime markedAt,
        String note
) {
    public boolean marked() {
        return outcome != null;
    }
}
