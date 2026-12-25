package com.pi4j.util;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SignalPatternTest {

    @Test
    void pulseDrivesStateThenInverse() {
        List<Boolean> states = new ArrayList<>();
        SignalPattern.pulse(Duration.ofMillis(10)).run(states::add);
        assertEquals(List.of(true, false), states);

        states.clear();
        SignalPattern.pulse(Duration.ofMillis(10), false).run(states::add);
        assertEquals(List.of(false, true), states);
    }

    @Test
    void blinkRepeatsAndSkipsFinalTrailingPause() {
        List<Boolean> states = new ArrayList<>();
        // 3 cycles with 10ms on and 500ms off: should sleep 10 + 500 + 10 + 500 + 10 = ~1030ms?
        // Keep test fast: 5ms on, 20ms off, 3 cycles => 5+20 + 5+20 + 5 = 55ms (trailing 20ms skipped).
        SignalPattern pattern = SignalPattern.blink(Duration.ofMillis(5), Duration.ofMillis(20)).repeat(3);
        pattern.run(states::add);
        assertEquals(List.of(true, false, true, false, true, false), states);
    }

    @Test
    void blinkSingleCycleMatchesPulseWithoutTrailingPause() {
        List<Boolean> states = new ArrayList<>();
        long start = System.nanoTime();
        SignalPattern.blink(Duration.ofMillis(10), Duration.ofSeconds(5)).run(states::add);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertEquals(List.of(true, false), states);
        assertTrue(elapsedMillis < 500, "Trailing off-duration should be skipped on final cycle, took " + elapsedMillis + "ms");
    }

    @Test
    void oddLengthMultiStepPatternEndsWithInverseToggle() {
        List<Boolean> states = new ArrayList<>();
        Duration step = Duration.ofMillis(5);
        SignalPattern.of(step, step, step).run(states::add);
        assertEquals(List.of(true, false, true, false), states);
    }

    @Test
    void fromBitsRunLengthEncodesStringAndBooleanArray() {
        Duration step = Duration.ofMillis(10);
        SignalPattern fromString = SignalPattern.fromBits("1110_1000", step);
        SignalPattern fromArray = SignalPattern.fromBits(step, true, true, true, false, true, false, false, false);

        assertEquals(fromArray, fromString);
        assertTrue(fromString.initialState());
        assertEquals(
            List.of(Duration.ofMillis(30), Duration.ofMillis(10), Duration.ofMillis(10), Duration.ofMillis(30)),
            fromString.durations()
        );
    }

    @Test
    void fromBitsSupportsLeadingZerosAndSingleBit() {
        Duration step = Duration.ofMillis(10);
        SignalPattern leadingZero = SignalPattern.fromBits("00 1 0", step);
        assertFalse(leadingZero.initialState());
        assertEquals(List.of(Duration.ofMillis(20), Duration.ofMillis(10), Duration.ofMillis(10)), leadingZero.durations());

        List<Boolean> singleBitStates = new ArrayList<>();
        SignalPattern.fromBits("1", Duration.ofMillis(5)).run(singleBitStates::add);
        assertEquals(List.of(true, false), singleBitStates);
    }

    @Test
    void immutableModifiersReturnNewInstancesWithoutMutatingOriginal() {
        Duration step = Duration.ofMillis(10);
        SignalPattern base = SignalPattern.blink(step);
        SignalPattern repeated = base.repeat(4);
        SignalPattern forever = base.repeatForever();
        SignalPattern inverted = base.inverted();
        SignalPattern precise = base.highPrecision(true);

        assertEquals(1, base.repeatCount());
        assertFalse(base.isRepeatingForever());
        assertTrue(base.initialState());
        assertFalse(base.isHighPrecision());

        assertEquals(4, repeated.repeatCount());
        assertTrue(forever.isRepeatingForever());
        assertEquals(SignalPattern.REPEAT_FOREVER, forever.repeatCount());
        assertFalse(inverted.initialState());
        assertTrue(precise.isHighPrecision());

        assertNotEquals(base, repeated);
        assertNotEquals(base, inverted);
        assertEquals(base, inverted.inverted());
        assertEquals(base.hashCode(), inverted.inverted().hashCode());
        assertTrue(forever.toString().contains("repeat=forever"));
    }

    @Test
    void defensiveCopyProtectsAgainstExternalArrayMutation() {
        Duration[] raw = {Duration.ofMillis(10), Duration.ofMillis(20)};
        SignalPattern pattern = SignalPattern.of(raw);
        raw[0] = Duration.ofSeconds(99);
        assertEquals(Duration.ofMillis(10), pattern.durations().getFirst());

        long[] rawNanos = {1_000_000L, 2_000_000L};
        SignalPattern nanosPattern = SignalPattern.ofNanos(rawNanos);
        rawNanos[0] = 99_000_000L;
        long[] exported = nanosPattern.durationsNanos();
        assertArrayEquals(new long[]{1_000_000L, 2_000_000L}, exported);
        exported[0] = 42L;
        assertEquals(1_000_000L, nanosPattern.durationsNanos()[0]);
    }

    @Test
    void nanosFactoriesMatchDurationFactories() {
        assertEquals(
            SignalPattern.of(Duration.ofMillis(10), Duration.ofMillis(20)),
            SignalPattern.ofNanos(10_000_000L, 20_000_000L)
        );
        assertEquals(
            SignalPattern.fromBits("110100", Duration.ofMillis(5)),
            SignalPattern.fromBitsNanos("110100", 5_000_000L)
        );
        assertEquals(
            SignalPattern.fromBits(Duration.ofMillis(5), true, false, true),
            SignalPattern.fromBitsNanos(5_000_000L, true, false, true)
        );
    }

    @Test
    void validatesArguments() {
        Duration step = Duration.ofMillis(10);
        Duration negative = Duration.ofMillis(-5);
        SignalPattern blink = SignalPattern.blink(step);
        SignalPattern pulse = SignalPattern.pulse(step);

        assertThrows(IllegalArgumentException.class, SignalPattern::of);
        assertThrows(IllegalArgumentException.class, SignalPattern::ofNanos);
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.ofNanos(0L));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.ofNanos(-1L));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.of((Duration) null));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.of(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.of(negative));

        assertThrows(IllegalArgumentException.class, () -> blink.repeat(0));
        assertThrows(IllegalArgumentException.class, () -> blink.repeat(-1));
        assertThrows(IllegalStateException.class, () -> pulse.repeat(2));
        assertThrows(IllegalStateException.class, pulse::repeatForever);

        assertThrows(NullPointerException.class, () -> SignalPattern.fromBits((String) null, step));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.fromBits("", step));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.fromBits(" _ ", step));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.fromBits("102", step));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.fromBits("10", Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.fromBitsNanos("10", 0L));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.fromBits(step));
        assertThrows(IllegalArgumentException.class, () -> SignalPattern.fromBitsNanos(1_000L));

        assertThrows(NullPointerException.class, () -> pulse.run(null));
    }

    @Test
    void runAsyncExecutesAndInvokesOnComplete() throws Exception {
        List<Boolean> states = new CopyOnWriteArrayList<>();
        AtomicBoolean completed = new AtomicBoolean(false);

        Future<Void> future = SignalPattern.blink(Duration.ofMillis(5))
            .repeat(2)
            .runAsync(states::add, () -> completed.set(true));

        future.get(2, TimeUnit.SECONDS);
        assertEquals(List.of(true, false, true, false), states);
        assertTrue(completed.get());
    }

    @Test
    void runAsyncRepeatForeverCancelsPromptlyWithoutCallingOnComplete() throws Exception {
        CountDownLatch firstTransitions = new CountDownLatch(3);
        AtomicBoolean completed = new AtomicBoolean(false);

        Future<Void> future = SignalPattern.blink(Duration.ofMillis(10))
            .repeatForever()
            .runAsync(b -> firstTransitions.countDown(), () -> completed.set(true));

        assertTrue(firstTransitions.await(2, TimeUnit.SECONDS), "Expected pattern to start toggling");
        assertTrue(future.cancel(true));
        assertThrows(CancellationException.class, () -> future.get(1, TimeUnit.SECONDS));
        assertFalse(completed.get(), "onComplete must not run when cancelled");
    }

    @Test
    void runAsyncSupportsCustomExecutor() throws Exception {
        List<Boolean> states = new CopyOnWriteArrayList<>();
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<Void> future = SignalPattern.pulse(Duration.ofMillis(5)).runAsync(states::add, executor);
            future.get(2, TimeUnit.SECONDS);
        }
        assertEquals(List.of(true, false), states);
    }
}
