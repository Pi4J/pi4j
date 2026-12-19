package com.pi4j.test.io.gpio.digital;

import com.pi4j.context.Context;
import com.pi4j.exception.Pi4JException;
import com.pi4j.io.gpio.digital.DigitalOutput;
import com.pi4j.io.gpio.digital.DigitalState;
import com.pi4j.plugin.mock.MockContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

public class DigitalOutputTest {

    private Context pi4j;

    @BeforeEach
    public void beforeTest() throws Pi4JException {
        pi4j = new MockContext();
    }

    @AfterEach
    public void afterTest() {
        try {
            pi4j.shutdown();
        } catch (Pi4JException e) { /* do nothing */ }
    }

    private DigitalOutput createOutput(DigitalState onState) {
        var config = DigitalOutput.newConfigBuilder()
            .id("test-output")
            .name("Test Digital Output")
            .bcm(1)
            .onState(onState)
            .build();
        return pi4j.create(config);
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testPulseHighPreservesPhysicalDigitalState() {
        // Even with active-low onState, legacy pulse drives physical HIGH then LOW
        var output = createOutput(DigitalState.LOW);
        List<DigitalState> transitions = new CopyOnWriteArrayList<>();
        output.addListener(e -> transitions.add(e.state()));
        AtomicBoolean callbackInvoked = new AtomicBoolean(false);

        output.pulse(10, TimeUnit.MILLISECONDS, DigitalState.HIGH, () -> {
            callbackInvoked.set(true);
            return null;
        });

        assertEquals(List.of(DigitalState.HIGH, DigitalState.LOW), transitions);
        assertTrue(callbackInvoked.get());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testPulseLowPreservesPhysicalDigitalState() {
        var output = createOutput(DigitalState.LOW);
        List<DigitalState> transitions = new CopyOnWriteArrayList<>();
        output.addListener(e -> transitions.add(e.state()));

        output.pulseLow(10, TimeUnit.MILLISECONDS);

        assertEquals(List.of(DigitalState.LOW, DigitalState.HIGH), transitions);
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBlinkCyclesAndInvokesCallback() {
        var output = createOutput(DigitalState.HIGH);
        List<DigitalState> transitions = new CopyOnWriteArrayList<>();
        output.addListener(e -> transitions.add(e.state()));
        AtomicBoolean callbackInvoked = new AtomicBoolean(false);

        output.blink(5, 3, TimeUnit.MILLISECONDS, DigitalState.HIGH, () -> {
            callbackInvoked.set(true);
            return null;
        });

        assertEquals(
            List.of(DigitalState.HIGH, DigitalState.LOW, DigitalState.HIGH, DigitalState.LOW, DigitalState.HIGH, DigitalState.LOW),
            transitions
        );
        assertTrue(callbackInvoked.get());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testPulseAsyncExecutesAndInvokesCallback() throws Exception {
        var output = createOutput(DigitalState.HIGH);
        List<DigitalState> transitions = new CopyOnWriteArrayList<>();
        output.addListener(e -> transitions.add(e.state()));
        AtomicBoolean pulseDone = new AtomicBoolean(false);

        Future<?> pulseFuture = output.pulseHighAsync(5, TimeUnit.MILLISECONDS, () -> {
            pulseDone.set(true);
            return null;
        });
        pulseFuture.get(2, TimeUnit.SECONDS);

        assertEquals(List.of(DigitalState.HIGH, DigitalState.LOW), transitions);
        assertTrue(pulseDone.get());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBlinkAsyncExecutesAndInvokesCallback() throws Exception {
        var output = createOutput(DigitalState.HIGH);
        List<DigitalState> transitions = new CopyOnWriteArrayList<>();
        output.addListener(e -> transitions.add(e.state()));
        AtomicBoolean blinkDone = new AtomicBoolean(false);

        Future<?> blinkFuture = output.blinkAsync(5, 2, TimeUnit.MILLISECONDS, DigitalState.LOW, () -> {
            blinkDone.set(true);
            return null;
        });
        blinkFuture.get(2, TimeUnit.SECONDS);

        assertEquals(
            List.of(DigitalState.LOW, DigitalState.HIGH, DigitalState.LOW, DigitalState.HIGH),
            transitions
        );
        assertTrue(blinkDone.get());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBlinkAsyncCanBeCancelledWithoutInvokingCallback() throws Exception {
        var output = createOutput(DigitalState.HIGH);
        CountDownLatch started = new CountDownLatch(1);
        output.addListener(e -> started.countDown());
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
    @SuppressWarnings("deprecation")
    public void testLegacyOperationsValidateArgumentsEagerly() {
        var output = createOutput(DigitalState.HIGH);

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
