package com.pi4j.util;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;

/**
 * Provide a way to set a sleep time -- and to materialize it immediately -- or later at a different place,
 * where the sleep time is actually required.
 * <p>
 * Device communication often requires delays between different operations. Just sleeping often will waste this time.
 * For instance, while waiting for a display to be ready to receive the next image, the next image could be
 * rendered already.
 * <p>
 * This class allows setting a delay after an operation imposing a delay -- but then defer its materialized until the
 * delay is actually required -- typically, immediately before the next IO operation.
 * <p>
 * The set call is chainable to make immediately materializing a call concise and simple.
 * <p>
 * If the high precision constructor parameter is set, active waiting will be used for
 * delay times below the precision of parking on Linux.
 */
public class Delay {

    private static long MAX_ACTIVE_WAITING_NANOS = 100_000;
    private static long MAX_PARKING_NANOS = 100_000_000;

    private final boolean highPrecision;
    private Instant busyUntil = Instant.now();

    /**
     * Creates a delay that uses normal (low-precision) waiting, suitable when sub-millisecond accuracy is not
     * required.
     */
    public Delay() {
        this(false);
    }

    /**
     * Creates a delay, optionally enabling high-precision waiting.
     *
     * @param highPrecision if {@code true}, active (busy) waiting is used for very short remaining delays that
     *                      fall below the precision achievable by thread parking on Linux
     */
    public Delay(boolean highPrecision) {
        this.highPrecision = highPrecision;
    }

    /**
     * Sets a delay in microseconds that will be materialized when materialize() is called.
     * <p>
     * If a delay was set already previously, it will only be overridden if it results in a later "busyUntil" time.
     * <p>
     * Typically called after device IO calls where it's known how long command processing will take and the
     * device will be ready again.
     *
     * @param micros the delay duration in microseconds
     * @return this instance for method chaining
     */
    public Delay setMicros(long micros) {
        return setNanos(micros * 1_000);
    }

    /**
     * Sets a delay in milliseconds that will be materialized when materialize() is called.
     * <p>
     * If a delay was set already previously, it will only be overridden if it results in a later "busyUntil" time.
     * <p>
     * Typically called after device IO calls where it's known how long command processing will take and the
     * device will be ready again.
     *
     * @param millis the delay duration in milliseconds
     * @return this instance for method chaining
     */
    public Delay setMillis(long millis) {
        return setNanos(millis * 1_000_000);
    }

    /**
     * Sets a delay in nanoseconds that will be materialized when materialize() is called.
     * <p>
     * If a delay was set already previously, it will only be overridden if it results in a later "busyUntil" time.
     * <p>
     * Typically called after device IO calls where it's known how long command processing will take and the
     * device will be ready again.
     *
     * @param nanos the delay duration in nanoseconds
     * @return this instance for method chaining
     */
    public Delay setNanos(long nanos) {
        Instant candidate = Instant.now().plusNanos(nanos);
        if (candidate.isAfter(busyUntil)) {
            busyUntil = candidate;
        }
        return this;
    }

    /**
     * Sets a delay from a {@link Duration} that will be materialized when {@link #materialize()} is called.
     * <p>
     * If a delay was set already previously, it will only be overridden if it results in a later "busyUntil" time.
     *
     * @param duration the delay duration
     * @return this instance for method chaining
     */
    public Delay set(Duration duration) {
        Objects.requireNonNull(duration, "duration must not be null");
        Instant candidate = Instant.now().plus(duration);
        if (candidate.isAfter(busyUntil)) {
            busyUntil = candidate;
        }
        return this;
    }

    /**
     * Returns the instant up to which a delay is currently pending.
     *
     * @return the instant when the requested delay will be over; may be in the past (no delay pending) or the future
     */
    public Instant getBusyUntil() {
        return busyUntil;
    }

    /**
     * Sleeps until the requested delay time has passed.
     * Depending on the remaining time and the high precision constructor setting,
     * active waiting or parking will be used for shorter time periods.
     * <p>
     * If an InterruptedException occurs during
     * sleeping, the exception will be re-thrown as RuntimeException.
     */
    public void materialize() {
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new RuntimeException(new InterruptedException());
            }
            long remaining = Instant.now().until(busyUntil, ChronoUnit.NANOS);
            if (remaining < 0) {
                break;
            } else if (highPrecision && remaining <= MAX_ACTIVE_WAITING_NANOS) {
                // Keep waiting actively
                Thread.onSpinWait();
            } else if (remaining <= MAX_PARKING_NANOS) {
                LockSupport.parkNanos(remaining - (highPrecision ? MAX_ACTIVE_WAITING_NANOS : 0));
            } else {
                remaining -= MAX_PARKING_NANOS;
                try {
                    Thread.sleep(remaining / 1_000_000, (int) (remaining % 1_000_000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
        }
    }
}
