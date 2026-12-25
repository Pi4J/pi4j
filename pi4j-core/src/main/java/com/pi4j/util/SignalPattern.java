package com.pi4j.util;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/**
 * Immutable definition of a timed sequence of alternating binary state transitions, usable for blinking LEDs,
 * generating pulses, playing Morse code, or driving any binary output ({@code Consumer<Boolean>}, such as
 * {@code output::setState}).
 * <p>
 * Internally, a pattern is stored as an initial boolean state and a primitive {@code long[]} of positive hold
 * durations in nanoseconds between state changes:
 * <ul>
 *     <li><b>Single-shot (odd length):</b> holds each state for its corresponding duration and finishes by
 *     toggling to the inverse state without sleeping afterward. For example, {@link #pulse(Duration)} has a single
 *     duration {@code [d]}: it sets {@code true}, waits {@code d}, and sets {@code false}.</li>
 *     <li><b>Cyclic (even length):</b> pairs each active hold duration with a following inactive duration so the
 *     pattern can be repeated cleanly. On the final repetition of a finite run, the trailing pause after the final
 *     state change is skipped (sleeps occur strictly between state changes).</li>
 * </ul>
 * <p>
 * Bit-vector patterns supplied via {@link #fromBits(String, Duration)}, {@link #fromBits(Duration, boolean...)},
 * {@link #fromBitsNanos(String, long)}, or {@link #fromBitsNanos(long, boolean...)} are run-length encoded into
 * alternating nanosecond durations at construction time so consecutive identical bits coalesce into a single write
 * and wait.
 * <p>
 * Instances are immutable and thread-safe and may be reused across multiple targets or stored as constants.
 * Timing is performed with {@link Delay}, overlapping target I/O latency with each step duration with zero
 * per-step heap allocations.
 */
public final class SignalPattern {

    /** Sentinel value indicating that a pattern repeats indefinitely until cancelled or interrupted. */
    public static final int REPEAT_FOREVER = -1;

    private static final ExecutorService DEFAULT_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final boolean initialState;
    private final long[] durationsNanos;
    private final int repeatCount;
    private final boolean highPrecision;

    private SignalPattern(
        boolean initialState,
        long[] durationsNanos,
        int repeatCount,
        boolean highPrecision,
        boolean copyAndValidateDurations
    ) {
        long[] stored;
        if (copyAndValidateDurations) {
            if (durationsNanos == null || durationsNanos.length == 0) {
                throw new IllegalArgumentException("At least one duration is required.");
            }
            stored = new long[durationsNanos.length];
            for (int i = 0; i < durationsNanos.length; i++) {
                long nanos = durationsNanos[i];
                if (nanos <= 0) {
                    throw new IllegalArgumentException("All durations must be positive (index " + i + ").");
                }
                stored[i] = nanos;
            }
        } else {
            stored = durationsNanos;
        }
        if (repeatCount != REPEAT_FOREVER && repeatCount < 1) {
            throw new IllegalArgumentException("Repeat count must be >= 1 or REPEAT_FOREVER.");
        }
        if (repeatCount != 1 && (stored.length & 1) != 0) {
            throw new IllegalStateException("Repeating patterns must have an even number of durations.");
        }
        this.initialState = initialState;
        this.durationsNanos = stored;
        this.repeatCount = repeatCount;
        this.highPrecision = highPrecision;
    }

    /**
     * Creates a single-shot pattern starting {@code true} with the given alternating nanosecond durations between
     * state changes.
     *
     * @param durationsNanos one or more positive durations in nanoseconds
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern ofNanos(long... durationsNanos) {
        return ofNanos(true, durationsNanos);
    }

    /**
     * Creates a single-shot pattern starting from {@code initialState} with the given alternating nanosecond
     * durations between state changes.
     *
     * @param initialState   the starting state
     * @param durationsNanos one or more positive durations in nanoseconds
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern ofNanos(boolean initialState, long... durationsNanos) {
        return new SignalPattern(initialState, durationsNanos, 1, false, true);
    }

    /**
     * Creates a single-shot pattern starting {@code true} with the given alternating durations between state changes.
     *
     * @param durations one or more positive durations
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern of(Duration... durations) {
        return of(true, durations);
    }

    /**
     * Creates a single-shot pattern starting from {@code initialState} with the given alternating durations between
     * state changes.
     *
     * @param initialState the starting state
     * @param durations    one or more positive durations
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern of(boolean initialState, Duration... durations) {
        if (durations == null || durations.length == 0) {
            throw new IllegalArgumentException("At least one duration is required.");
        }
        long[] nanos = new long[durations.length];
        for (int i = 0; i < durations.length; i++) {
            nanos[i] = toPositiveNanos(durations[i], i);
        }
        return new SignalPattern(initialState, nanos, 1, false, false);
    }

    /**
     * Creates a single pulse that drives {@code true} for {@code duration} and then returns to {@code false}.
     *
     * @param duration the positive pulse duration
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern pulse(Duration duration) {
        return pulse(duration, true);
    }

    /**
     * Creates a single pulse that drives {@code state} for {@code duration} and then returns to {@code !state}.
     *
     * @param duration the positive pulse duration
     * @param state    the state held during the pulse
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern pulse(Duration duration, boolean state) {
        long nanos = toPositiveNanos(duration, 0);
        return new SignalPattern(state, new long[]{nanos}, 1, false, false);
    }

    /**
     * Creates a symmetric blink cycle ({@code true} for {@code duration}, {@code false} for {@code duration}).
     * Chain with {@link #repeat(int)} or {@link #repeatForever()} to blink multiple times.
     *
     * @param duration the positive on/off half-period duration
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern blink(Duration duration) {
        long nanos = toPositiveNanos(duration, 0);
        return new SignalPattern(true, new long[]{nanos, nanos}, 1, false, false);
    }

    /**
     * Creates an asymmetric blink cycle ({@code true} for {@code onDuration}, {@code false} for {@code offDuration}).
     * Chain with {@link #repeat(int)} or {@link #repeatForever()} to blink multiple times.
     *
     * @param onDuration  the positive duration for the {@code true} state
     * @param offDuration the positive duration for the {@code false} state
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern blink(Duration onDuration, Duration offDuration) {
        long onNanos = toPositiveNanos(onDuration, 0);
        long offNanos = toPositiveNanos(offDuration, 1);
        return new SignalPattern(true, new long[]{onNanos, offNanos}, 1, false, false);
    }

    /**
     * Creates a pattern by run-length encoding a bit string such as {@code "101000"} or
     * {@code "10101_000_11101110111_000_10101_000"}. Characters {@code '1'} and {@code '0'} represent {@code true}
     * and {@code false}; whitespace and underscores ({@code '_'}) are ignored as visual separators.
     *
     * @param pattern      the bit string containing at least one {@code '0'} or {@code '1'}
     * @param stepDuration the positive duration of a single bit
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern fromBits(String pattern, Duration stepDuration) {
        return fromBitsNanos(pattern, toPositiveStepNanos(stepDuration));
    }

    /**
     * Creates a pattern by run-length encoding a bit string using a nanosecond step duration.
     * Characters {@code '1'} and {@code '0'} represent {@code true} and {@code false}; whitespace and underscores
     * ({@code '_'}) are ignored as visual separators.
     *
     * @param pattern   the bit string containing at least one {@code '0'} or {@code '1'}
     * @param stepNanos the positive duration of a single bit in nanoseconds
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern fromBitsNanos(String pattern, long stepNanos) {
        Objects.requireNonNull(pattern, "pattern must not be null");
        validateStepNanos(stepNanos);

        boolean[] bits = new boolean[pattern.length()];
        int count = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '1') {
                bits[count++] = true;
            } else if (c == '0') {
                bits[count++] = false;
            } else if (c != '_' && !Character.isWhitespace(c)) {
                throw new IllegalArgumentException("Unexpected character '" + c + "' in bit pattern at index " + i + ".");
            }
        }
        if (count == 0) {
            throw new IllegalArgumentException("Bit pattern must contain at least one '0' or '1'.");
        }
        return fromBitsRange(stepNanos, bits, count);
    }

    /**
     * Creates a pattern by run-length encoding a sequence of boolean bit values.
     *
     * @param stepDuration the positive duration of a single bit
     * @param bits         one or more bit values
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern fromBits(Duration stepDuration, boolean... bits) {
        return fromBitsNanos(toPositiveStepNanos(stepDuration), bits);
    }

    /**
     * Creates a pattern by run-length encoding a sequence of boolean bit values using a nanosecond step duration.
     *
     * @param stepNanos the positive duration of a single bit in nanoseconds
     * @param bits      one or more bit values
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern fromBitsNanos(long stepNanos, boolean... bits) {
        validateStepNanos(stepNanos);
        if (bits == null || bits.length == 0) {
            throw new IllegalArgumentException("At least one bit is required.");
        }
        return fromBitsRange(stepNanos, bits, bits.length);
    }

    private static long toPositiveNanos(Duration duration, int index) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException("All durations must be positive (index " + index + ").");
        }
        return duration.toNanos();
    }

    private static long toPositiveStepNanos(Duration stepDuration) {
        if (stepDuration == null || stepDuration.isNegative() || stepDuration.isZero()) {
            throw new IllegalArgumentException("Step duration must be positive.");
        }
        return stepDuration.toNanos();
    }

    private static void validateStepNanos(long stepNanos) {
        if (stepNanos <= 0) {
            throw new IllegalArgumentException("Step duration must be positive.");
        }
    }

    private static SignalPattern fromBitsRange(long stepNanos, boolean[] bits, int length) {
        boolean first = bits[0];
        long[] runs = new long[length];
        int runCount = 0;
        boolean current = first;
        long runLength = 1;
        for (int i = 1; i < length; i++) {
            if (bits[i] == current) {
                runLength++;
            } else {
                runs[runCount++] = Math.multiplyExact(stepNanos, runLength);
                current = bits[i];
                runLength = 1;
            }
        }
        runs[runCount++] = Math.multiplyExact(stepNanos, runLength);
        long[] trimmed = (runCount == length) ? runs : Arrays.copyOf(runs, runCount);
        return new SignalPattern(first, trimmed, 1, false, false);
    }

    /**
     * Returns a copy of this pattern repeated {@code count} times.
     * Repeating more than once requires an even number of durations so each cycle returns to the starting polarity.
     *
     * @param count number of repetitions (must be {@code >= 1})
     * @return a new {@code SignalPattern}
     */
    public SignalPattern repeat(int count) {
        if (count < 1) {
            throw new IllegalArgumentException("Repeat count must be >= 1.");
        }
        return new SignalPattern(initialState, durationsNanos, count, highPrecision, false);
    }

    /**
     * Returns a copy of this pattern configured to repeat indefinitely until cancelled or interrupted.
     * Requires an even number of durations so each cycle returns to the starting polarity.
     *
     * @return a new {@code SignalPattern}
     */
    public SignalPattern repeatForever() {
        return new SignalPattern(initialState, durationsNanos, REPEAT_FOREVER, highPrecision, false);
    }

    /**
     * Returns a copy of this pattern with its starting state inverted.
     *
     * @return a new {@code SignalPattern}
     */
    public SignalPattern inverted() {
        return new SignalPattern(!initialState, durationsNanos, repeatCount, highPrecision, false);
    }

    /**
     * Returns a copy of this pattern with high-precision waiting enabled or disabled on the underlying {@link Delay}.
     *
     * @param highPrecision {@code true} to enable active waiting for sub-millisecond remainders
     * @return a new {@code SignalPattern}
     */
    public SignalPattern highPrecision(boolean highPrecision) {
        return new SignalPattern(initialState, durationsNanos, repeatCount, highPrecision, false);
    }

    /**
     * Returns the initial boolean state of this pattern.
     *
     * @return {@code true} if the pattern begins active/high, {@code false} otherwise
     */
    public boolean initialState() {
        return initialState;
    }

    /**
     * Returns a defensive copy of the alternating hold durations between state changes, in nanoseconds.
     *
     * @return the positive hold durations in nanoseconds
     */
    public long[] durationsNanos() {
        return durationsNanos.clone();
    }

    /**
     * Returns an unmodifiable view of the alternating hold durations between state changes.
     *
     * @return the positive hold durations
     */
    public List<Duration> durations() {
        Duration[] list = new Duration[durationsNanos.length];
        for (int i = 0; i < durationsNanos.length; i++) {
            list[i] = Duration.ofNanos(durationsNanos[i]);
        }
        return List.of(list);
    }

    /**
     * Returns the repeat count, or {@link #REPEAT_FOREVER} if this pattern repeats indefinitely.
     *
     * @return the repeat count or {@link #REPEAT_FOREVER}
     */
    public int repeatCount() {
        return repeatCount;
    }

    /**
     * Returns whether this pattern repeats indefinitely.
     *
     * @return {@code true} if repeating forever
     */
    public boolean isRepeatingForever() {
        return repeatCount == REPEAT_FOREVER;
    }

    /**
     * Returns whether high-precision waiting is enabled.
     *
     * @return {@code true} if high-precision waiting is enabled
     */
    public boolean isHighPrecision() {
        return highPrecision;
    }

    /**
     * Executes this pattern synchronously on the calling thread, driving {@code target} through each state
     * transition and sleeping between transitions via {@link Delay}.
     * <p>
     * If the calling thread is interrupted, the interrupt status is preserved and a {@link RuntimeException}
     * wrapping {@link InterruptedException} is thrown.
     *
     * @param target the consumer receiving each boolean state transition (e.g. {@code output::setState})
     */
    public void run(Consumer<Boolean> target) {
        Objects.requireNonNull(target, "target must not be null");
        if (Thread.currentThread().isInterrupted()) {
            throw new RuntimeException(new InterruptedException());
        }

        Delay delay = new Delay(highPrecision);
        boolean even = (durationsNanos.length & 1) == 0;
        long iteration = 0;

        while (repeatCount == REPEAT_FOREVER || iteration < repeatCount) {
            boolean isLastIteration = (repeatCount != REPEAT_FOREVER) && (iteration == repeatCount - 1);
            boolean state = initialState;

            for (int i = 0; i < durationsNanos.length; i++) {
                boolean isFinalEvenPause = even && isLastIteration && (i == durationsNanos.length - 1);
                if (isFinalEvenPause) {
                    target.accept(state);
                } else {
                    delay.setNanos(durationsNanos[i]);
                    target.accept(state);
                    delay.materialize();
                }
                state = !state;
            }

            if (!even) {
                target.accept(state);
            }

            iteration++;
        }
    }

    /**
     * Executes this pattern asynchronously on a virtual thread. Cancel the returned {@link Future} with
     * {@code cancel(true)} to stop a running or repeating pattern.
     *
     * @param target the consumer receiving each boolean state transition
     * @return a {@link Future} representing the asynchronous execution
     */
    public Future<Void> runAsync(Consumer<Boolean> target) {
        return runAsync(target, null, DEFAULT_EXECUTOR);
    }

    /**
     * Executes this pattern asynchronously on the given {@link ExecutorService}.
     *
     * @param target   the consumer receiving each boolean state transition
     * @param executor the executor to submit the task to
     * @return a {@link Future} representing the asynchronous execution
     */
    public Future<Void> runAsync(Consumer<Boolean> target, ExecutorService executor) {
        return runAsync(target, null, executor);
    }

    /**
     * Executes this pattern asynchronously on a virtual thread and invokes {@code onComplete} if the pattern
     * finishes normally (not invoked if cancelled or interrupted).
     *
     * @param target     the consumer receiving each boolean state transition
     * @param onComplete an optional completion action, or {@code null}
     * @return a {@link Future} representing the asynchronous execution
     */
    public Future<Void> runAsync(Consumer<Boolean> target, Runnable onComplete) {
        return runAsync(target, onComplete, DEFAULT_EXECUTOR);
    }

    /**
     * Executes this pattern asynchronously on the given {@link ExecutorService} and invokes {@code onComplete} if
     * the pattern finishes normally (not invoked if cancelled or interrupted).
     *
     * @param target     the consumer receiving each boolean state transition
     * @param onComplete an optional completion action, or {@code null}
     * @param executor   the executor to submit the task to
     * @return a {@link Future} representing the asynchronous execution
     */
    public Future<Void> runAsync(Consumer<Boolean> target, Runnable onComplete, ExecutorService executor) {
        Objects.requireNonNull(target, "target must not be null");
        Objects.requireNonNull(executor, "executor must not be null");
        return executor.submit(() -> {
            run(target);
            if (onComplete != null) {
                onComplete.run();
            }
        }, null);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof SignalPattern other)) {
            return false;
        }
        return initialState == other.initialState
            && repeatCount == other.repeatCount
            && highPrecision == other.highPrecision
            && Arrays.equals(durationsNanos, other.durationsNanos);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(initialState, repeatCount, highPrecision);
        return 31 * result + Arrays.hashCode(durationsNanos);
    }

    @Override
    public String toString() {
        return "SignalPattern["
            + "initialState=" + initialState
            + ", durationsNanos=" + Arrays.toString(durationsNanos)
            + ", repeat=" + (repeatCount == REPEAT_FOREVER ? "forever" : repeatCount)
            + ", highPrecision=" + highPrecision
            + "]";
    }
}
