package com.pi4j.io.gpio.digital;

import com.pi4j.io.exception.IOException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("deprecation")
class DigitalOutputOperationsTest {

    private static class RecordingDigitalOutput extends DigitalOutputBase {
        final List<DigitalState> transitions = new CopyOnWriteArrayList<>();

        RecordingDigitalOutput(DigitalState onState) {
            super(DigitalOutput.newConfigBuilder().bcm(17).onState(onState).build(), null);
        }

        @Override
        public DigitalOutput state(DigitalState state) throws IOException {
            transitions.add(state);
            return super.state(state);
        }
    }

    @Test
    void pulseHighAndLowPreservePhysicalDigitalState() {
        // Even with active-low onState, legacy pulseHigh/pulseLow drive physical HIGH/LOW
        RecordingDigitalOutput output = new RecordingDigitalOutput(DigitalState.LOW);
        AtomicBoolean callbackInvoked = new AtomicBoolean(false);

        output.pulse(10, TimeUnit.MILLISECONDS, DigitalState.HIGH, () -> {
            callbackInvoked.set(true);
            return null;
        });

        assertEquals(List.of(DigitalState.HIGH, DigitalState.LOW), output.transitions);
        assertTrue(callbackInvoked.get());

        output.transitions.clear();
        output.pulseLow(10, TimeUnit.MILLISECONDS);
        assertEquals(List.of(DigitalState.LOW, DigitalState.HIGH), output.transitions);
    }

    @Test
    void blinkCyclesAndInvokesCallback() {
        RecordingDigitalOutput output = new RecordingDigitalOutput(DigitalState.HIGH);
        AtomicBoolean callbackInvoked = new AtomicBoolean(false);

        output.blink(5, 3, TimeUnit.MILLISECONDS, DigitalState.HIGH, () -> {
            callbackInvoked.set(true);
            return null;
        });

        assertEquals(
            List.of(DigitalState.HIGH, DigitalState.LOW, DigitalState.HIGH, DigitalState.LOW, DigitalState.HIGH, DigitalState.LOW),
            output.transitions
        );
        assertTrue(callbackInvoked.get());
    }

    @Test
    void pulseAsyncAndBlinkAsyncExecuteAndInvokeCallback() throws Exception {
        RecordingDigitalOutput output = new RecordingDigitalOutput(DigitalState.HIGH);
        AtomicBoolean pulseDone = new AtomicBoolean(false);
        AtomicBoolean blinkDone = new AtomicBoolean(false);

        Future<?> pulseFuture = output.pulseHighAsync(5, TimeUnit.MILLISECONDS, () -> {
            pulseDone.set(true);
            return null;
        });
        pulseFuture.get(2, TimeUnit.SECONDS);
        assertEquals(List.of(DigitalState.HIGH, DigitalState.LOW), output.transitions);
        assertTrue(pulseDone.get());

        output.transitions.clear();
        Future<?> blinkFuture = output.blinkAsync(5, 2, TimeUnit.MILLISECONDS, DigitalState.LOW, () -> {
            blinkDone.set(true);
            return null;
        });
        blinkFuture.get(2, TimeUnit.SECONDS);
        assertEquals(
            List.of(DigitalState.LOW, DigitalState.HIGH, DigitalState.LOW, DigitalState.HIGH),
            output.transitions
        );
        assertTrue(blinkDone.get());
    }

    @Test
    void blinkAsyncCanBeCancelledWithoutInvokingCallback() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        RecordingDigitalOutput output = new RecordingDigitalOutput(DigitalState.HIGH) {
            @Override
            public DigitalOutput state(DigitalState state) throws IOException {
                started.countDown();
                return super.state(state);
            }
        };
        AtomicBoolean callbackInvoked = new AtomicBoolean(false);

        Future<?> future = output.blinkAsync(5, 100, TimeUnit.SECONDS, DigitalState.HIGH, () -> {
            callbackInvoked.set(true);
            return null;
        });

        assertTrue(started.await(1, TimeUnit.SECONDS));
        assertTrue(future.cancel(true));
        assertThrows(CancellationException.class, () -> future.get(1, TimeUnit.SECONDS));
        assertFalse(callbackInvoked.get());
    }

    @Test
    void validatesLegacyArgumentsEagerly() {
        RecordingDigitalOutput output = new RecordingDigitalOutput(DigitalState.HIGH);

        assertThrows(IllegalArgumentException.class, () -> output.pulse(0, TimeUnit.MILLISECONDS));
        assertThrows(IllegalArgumentException.class, () -> output.pulse(-1, TimeUnit.MILLISECONDS));
        assertThrows(IllegalArgumentException.class, () -> output.pulseAsync(0, TimeUnit.MILLISECONDS));
        assertThrows(IllegalArgumentException.class, () -> output.pulse(10, TimeUnit.NANOSECONDS));
        assertThrows(IllegalArgumentException.class, () -> output.pulse(10, TimeUnit.MICROSECONDS));
        assertThrows(IllegalArgumentException.class, () -> output.pulse(1, TimeUnit.DAYS));

        assertThrows(IllegalArgumentException.class, () -> output.blink(0, 5, TimeUnit.MILLISECONDS));
        assertThrows(IllegalArgumentException.class, () -> output.blink(5, 0, TimeUnit.MILLISECONDS));
        assertThrows(IllegalArgumentException.class, () -> output.blinkAsync(5, 0, TimeUnit.MILLISECONDS));
        assertThrows(IllegalArgumentException.class, () -> output.blinkAsync(5, 2, TimeUnit.MICROSECONDS));
    }
}
