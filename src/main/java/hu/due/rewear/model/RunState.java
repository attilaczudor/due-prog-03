package hu.due.rewear.model;

/**
 * A collection run's life: planned at the desk, out on the road, back at the warehouse, then received into
 * stock. A planned run can be cancelled before it leaves; a received one is closed for good.
 */
public enum RunState {
    PLANNED,
    OUT,
    RETURNED,
    RECEIVED,
    CANCELLED;

    /** A driver or a van is busy while a run of theirs is planned, out, or back but not yet received. */
    public boolean isOpen() {
        return this == PLANNED || this == OUT || this == RETURNED;
    }
}
