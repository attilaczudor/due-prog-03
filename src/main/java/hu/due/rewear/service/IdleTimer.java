package hu.due.rewear.service;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * How long nobody has touched the keyboard or mouse. Wall-clock time, so that a computer that slept through
 * the limit counts as idle when it wakes.
 */
public final class IdleTimer {

    /** The station computers lock after this long without input. */
    public static final Duration STATION_LIMIT = Duration.ofMinutes(15);

    private final LongSupplier millis;
    private final long limit;
    private long lastInput;

    public IdleTimer(LongSupplier millis, Duration limit) {
        this.millis = millis;
        this.limit = limit.toMillis();
        restart();
    }

    public boolean expired() {
        return millis.getAsLong() - lastInput >= limit;
    }

    /**
     * Records input. Returns {@code false}, recording nothing, when the limit had already passed: the first
     * key after a long absence must find the screen locked, not restart the countdown.
     */
    public boolean input() {
        if (expired()) {
            return false;
        }
        lastInput = millis.getAsLong();
        return true;
    }

    public void restart() {
        lastInput = millis.getAsLong();
    }
}
