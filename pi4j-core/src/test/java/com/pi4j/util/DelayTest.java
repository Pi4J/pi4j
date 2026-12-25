package com.pi4j.util;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DelayTest {

    @Test
    void setDurationWaitsAtLeastRequestedTime() {
        Delay delay = new Delay();
        long start = System.nanoTime();
        delay.set(Duration.ofMillis(20)).materialize();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsedMillis >= 15, "Expected delay of ~20ms, was " + elapsedMillis + "ms");
    }

    @Test
    void setDurationRejectsNull() {
        Delay delay = new Delay();
        assertThrows(NullPointerException.class, () -> delay.set(null));
    }

    @Test
    void setKeepsLaterDeadlineAndReportsBusyUntil() {
        Delay delay = new Delay();
        delay.setMillis(500);
        var initialDeadline = delay.getBusyUntil();
        delay.setMillis(10);
        // Shorter delay should not pull the pending deadline backward
        assertFalse(delay.getBusyUntil().isBefore(initialDeadline.minusMillis(5)));
    }

    @Test
    void materializeAbortsImmediatelyWhenAlreadyInterrupted() {
        for (boolean highPrecision : new boolean[]{false, true}) {
            Delay delay = new Delay(highPrecision);
            delay.set(Duration.ofSeconds(5));
            Thread.currentThread().interrupt();
            try {
                long start = System.nanoTime();
                RuntimeException ex = assertThrows(RuntimeException.class, delay::materialize);
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertInstanceOf(InterruptedException.class, ex.getCause());
                assertTrue(Thread.currentThread().isInterrupted(), "Interrupt status should be preserved");
                assertTrue(elapsedMillis < 200, "Expected immediate abort, took " + elapsedMillis + "ms");
            } finally {
                Thread.interrupted(); // clear interrupt flag for subsequent tests
            }
        }
    }

    @Test
    void materializeInterruptsDuringShortPark() throws Exception {
        // <= 100ms enters LockSupport.parkNanos rather than Thread.sleep
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interruptedPreserved = new AtomicBoolean(false);
        AtomicReference<Throwable> thrown = new AtomicReference<>();

        Thread worker = Thread.ofVirtual().start(() -> {
            Delay delay = new Delay(false);
            delay.set(Duration.ofMillis(90));
            started.countDown();
            try {
                delay.materialize();
            } catch (Throwable t) {
                thrown.set(t);
                interruptedPreserved.set(Thread.currentThread().isInterrupted());
            }
        });

        assertTrue(started.await(1, TimeUnit.SECONDS));
        awaitTimedWaiting(worker);
        long interruptStart = System.nanoTime();
        worker.interrupt();
        worker.join(1000);
        long stopLatencyMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interruptStart);

        assertFalse(worker.isAlive(), "Worker thread should have terminated");
        assertNotNull(thrown.get(), "Expected RuntimeException wrapping InterruptedException");
        assertInstanceOf(InterruptedException.class, thrown.get().getCause());
        assertTrue(interruptedPreserved.get(), "Interrupt status should be preserved");
        assertTrue(stopLatencyMillis < 50, "Expected prompt abort on park interrupt, took " + stopLatencyMillis + "ms");
    }

    @Test
    void materializeInterruptsDuringLongSleep() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interruptedPreserved = new AtomicBoolean(false);
        AtomicReference<Throwable> thrown = new AtomicReference<>();

        Thread worker = Thread.ofVirtual().start(() -> {
            Delay delay = new Delay(false);
            delay.set(Duration.ofSeconds(10));
            started.countDown();
            try {
                delay.materialize();
            } catch (Throwable t) {
                thrown.set(t);
                interruptedPreserved.set(Thread.currentThread().isInterrupted());
            }
        });

        assertTrue(started.await(1, TimeUnit.SECONDS));
        awaitTimedWaiting(worker);
        long interruptStart = System.nanoTime();
        worker.interrupt();
        worker.join(1000);
        long stopLatencyMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interruptStart);

        assertFalse(worker.isAlive(), "Worker thread should have terminated");
        assertNotNull(thrown.get());
        assertInstanceOf(InterruptedException.class, thrown.get().getCause());
        assertTrue(interruptedPreserved.get());
        assertTrue(stopLatencyMillis < 200, "Expected prompt abort on sleep interrupt, took " + stopLatencyMillis + "ms");
    }

    private static void awaitTimedWaiting(Thread worker) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (worker.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(Thread.State.TIMED_WAITING, worker.getState(), "Worker should be blocked in materialize()");
    }
}
