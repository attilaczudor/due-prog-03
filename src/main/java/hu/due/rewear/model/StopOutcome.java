package hu.due.rewear.model;

/** What the driver found at a container: emptied it, found it empty, overflowing, damaged, or could not reach it. */
public enum StopOutcome {
    EMPTIED,
    EMPTY,
    OVERFLOWING,
    DAMAGED,
    NO_ACCESS
}
