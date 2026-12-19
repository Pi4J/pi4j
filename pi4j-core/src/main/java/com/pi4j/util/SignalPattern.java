package com.pi4j.util;

import java.time.Duration;
import java.util.ArrayList;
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
 * Internally, a pattern is represented as an initial boolean state and a non-empty sequence of positive hold
 * durations between state changes:
 * <ul>
 *     <li><b>Single-shot (odd length):</b> holds each state for its corresponding duration and finishes by
 *     toggling to the inverse state without sleeping afterward. For example, {@link #pulse(Duration)} has a single
 *     duration {@code [d]}: it sets {@code true}, waits {@code d}, and sets {@code false}.</li>
 *     <li><b>Cyclic (even length):</b> pairs each active hold duration with a following inactive duration so the
 *     pattern can be repeated cleanly. On the final repetition of a finite run, the trailing pause after the final
 *     state change is skipped (sleeps occur strictly between state changes).</li>
 * </ul>
 * <p>
 * Bit-vector patterns supplied via {@link #fromBits(String, Duration)} or {@link #fromBits(Duration, boolean...)}
 * are run-length encoded into alternating durations at construction time so consecutive identical bits coalesce
 * into a single write and wait.
 * <p>
 * Instances are immutable and thread-safe and may be reused across multiple targets or stored as constants.
 * Timing is performed with {@link Delay}, overlapping target I/O latency with each step duration.
 */
public final class SignalPattern {

    /** Sentinel value indicating that a pattern repeats indefinitely until cancelled or interrupted. */
    public static final int REPEAT_FOREVER = -1;

    private static final ExecutorService DEFAULT_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final boolean initialState;
    private final Duration[] durations;
    private final int repeatCount;
    private final boolean highPrecision;

    private SignalPattern(boolean initialState, Duration[] durations, int repeatCount, boolean highPrecision) {
        if (durations == null || durations.length == 0) {
            throw new IllegalArgumentException("At least one duration is required.");
        }
        Duration[] copy = new Duration[durations.length];
        for (int i = 0; i < durations.length; i++) {
            Duration d = durations[i];
            if (d == null || d.isNegative() || d.isZero()) {
                throw new IllegalArgumentException("All durations must be positive (index " + i + ").");
            }
            copy[i] = d;
        }
        if (repeatCount != REPEAT_FOREVER && repeatCount < 1) {
            throw new IllegalArgumentException("Repeat count must be >= 1 or REPEAT_FOREVER.");
        }
        if (repeatCount != 1 && (copy.length & 1) != 0) {
            throw new IllegalStateException("Repeating patterns must have an even number of durations.");
        }
        this.initialState = initialState;
        this.durations = copy;
        this.repeatCount = repeatCount;
        this.highPrecision = highPrecision;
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
        return new SignalPattern(initialState, durations, 1, false);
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
        return new SignalPattern(state, new Duration[]{duration}, 1, false);
    }

    /**
     * Creates a symmetric blink cycle ({@code true} for {@code duration}, {@code false} for {@code duration}).
     * Chain with {@link #repeat(int)} or {@link #repeatForever()} to blink multiple times.
     *
     * @param duration the positive on/off half-period duration
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern blink(Duration duration) {
        return blink(duration, duration);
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
        return new SignalPattern(true, new Duration[]{onDuration, offDuration}, 1, false);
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
        Objects.requireNonNull(pattern, "pattern must not be null");
        validateStepDuration(stepDuration);

        boolean[] bits = new boolean[pattern.length()];
        int count = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '1') {
                bits[count++] = true;
            } else if (c == '0') {
                bits[count++] = false;
            } else if (c == '_' || Character.isWhitespace(c)) {
                continue;
            } else {
                throw new IllegalArgumentException("Unexpected character '" + c + "' in bit pattern at index " + i + ".");
            }
        }
        if (count == 0) {
            throw new IllegalArgumentException("Bit pattern must contain at least one '0' or '1'.");
        }
        return fromBitsRange(stepDuration, bits, count);
    }

    /**
     * Creates a pattern by run-length encoding a sequence of boolean bit values.
     *
     * @param stepDuration the positive duration of a single bit
     * @param bits         one or more bit values
     * @return a new {@code SignalPattern}
     */
    public static SignalPattern fromBits(Duration stepDuration, boolean... bits) {
        validateStepDuration(stepDuration);
        if (bits == null || bits.length == 0) {
            throw new IllegalArgumentException("At least one bit is required.");
        }
        return fromBitsRange(stepDuration, bits, bits.length);
    }

    private static void validateStepDuration(Duration stepDuration) {
        if (stepDuration == null || stepDuration.isNegative() || stepDuration.isZero()) {
            throw new IllegalArgumentException("Step duration must be positive.");
        }
    }

    private static SignalPattern fromBitsRange(Duration stepDuration, boolean[] bits, int length) {
        boolean first = bits[0];
        List<Duration> runs = new ArrayList<>();
        boolean current = first;
        long runLength = 1;
        for (int i = 1; i < length; i++) {
            if (bits[i] == current) {
                runLength++;
            } else {
                runs.add(stepDuration.multipliedBy(runLength));
                current = bits[i];
                runLength = 1;
            }
        }
        runs.add(stepDuration.multipliedBy(runLength));
        return new SignalPattern(first, runs.toArray(Duration[]::new), 1, false);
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
        return new SignalPattern(initialState, durations, count, highPrecision);
    }

    /**
     * Returns a copy of this pattern configured to repeat indefinitely until cancelled or interrupted.
     * Requires an even number of durations so each cycle returns to the starting polarity.
     *
     * @return a new {@code SignalPattern}
     */
    public SignalPattern repeatForever() {
        return new SignalPattern(initialState, durations, REPEAT_FOREVER, highPrecision);
    }

    /**
     * Returns a copy of this pattern with its starting state inverted.
     *
     * @return a new {@code SignalPattern}
     */
    public SignalPattern inverted() {
        return new SignalPattern(!initialState, durations, repeatCount, highPrecision);
    }

    /**
     * Returns a copy of this pattern with high-precision waiting enabled or disabled on the underlying {@link Delay}.
     *
     * @param highPrecision {@code true} to enable active waiting for sub-millisecond remainders
     * @return a new {@code SignalPattern}
     */
    public SignalPattern highPrecision(boolean highPrecision) {
        return new SignalPattern(initialState, durations, repeatCount, highPrecision);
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
     * Returns an unmodifiable view of the alternating hold durations between state changes.
     *
     * @return the positive hold durations
     */
    public List<Duration> durations() {
        return List.of(durations);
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
        boolean even = (durations.length & 1) == 0;
        long iteration = 0;

        while (repeatCount == REPEAT_FOREVER || iteration < repeatCount) {
            boolean isLastIteration = (repeatCount != REPEAT_FOREVER) && (iteration == repeatCount - 1);
            boolean state = initialState;

            for (int i = 0; i < durations.length; i++) {
                boolean isFinalEvenPause = even && isLastIteration && (i == durations.length - 1);
                if (isFinalEvenPause) {
                    target.accept(state);
                } else {
                    delay.set(durations[i]);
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
    public Future<?> runAsync(Consumer<Boolean> target) {
        return runAsync(target, null, DEFAULT_EXECUTOR);
    }

    /**
     * Executes this pattern asynchronously on the given {@link ExecutorService}.
     *
     * @param target   the consumer receiving each boolean state transition
     * @param executor the executor to submit the task to
     * @return a {@link Future} representing the asynchronous execution
     */
    public Future<?> runAsync(Consumer<Boolean> target, ExecutorService executor) {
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
    public Future<?> runAsync(Consumer<Boolean> target, Runnable onComplete) {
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
    public Future<?> runAsync(Consumer<Boolean> target, Runnable onComplete, ExecutorService executor) {
        Objects.requireNonNull(target, "target must not be null");
        Objects.requireNonNull(executor, "executor must not be null");
        return executor.submit(() -> {
            run(target);
            if (onComplete != null) {
                onComplete.run();
            }
        });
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
            && Arrays.equals(durations, other.durations);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(initialState, repeatCount, highPrecision);
        return 31 * result + Arrays.hashCode(durations);
    }

    @Override
    public String toString() {
        return "SignalPattern["
            + "initialState=" + initialState
            + ", durations=" + Arrays.toString(durations)
            + ", repeat=" + (repeatCount == REPEAT_FOREVER ? "forever" : repeatCount)
            + ", highPrecision=" + highPrecision
            + "]";
    }
}
