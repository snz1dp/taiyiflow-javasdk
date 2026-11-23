package io.taiyiflow.sdk.starter;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DigitalWorkerLifecycleTest {

    @Test
    void startsAndStopsWorkerWithoutResidualProcesses() throws Exception {
        StubWorkerControl worker = new StubWorkerControl();
        DigitalWorkerLifecycle lifecycle = new DigitalWorkerLifecycle(worker);

        assertFalse(lifecycle.isRunning());
        lifecycle.start();
        assertTrue(lifecycle.isRunning());
        assertEquals(1, worker.activeProcesses);

        lifecycle.stop();

        assertFalse(lifecycle.isRunning());
        assertEquals(0, worker.activeProcesses);
        assertEquals(1, worker.startCount);
        assertEquals(1, worker.stopCount);
    }

    @Test
    void gracefulStopClosesWorkerAndAlwaysRunsCallback() throws Exception {
        StubWorkerControl worker = new StubWorkerControl();
        AtomicBoolean callbackRan = new AtomicBoolean();
        DigitalWorkerLifecycle lifecycle = new DigitalWorkerLifecycle(worker);
        lifecycle.start();

        lifecycle.stop(() -> callbackRan.set(true));

        assertTrue(callbackRan.get());
        assertFalse(lifecycle.isRunning());
        assertEquals(0, worker.activeProcesses);
        assertEquals(1, worker.stopCount);
    }

    @Test
    void failedStartDoesNotMarkLifecycleRunning() {
        StubWorkerControl worker = new StubWorkerControl();
        Exception failure = new Exception("start failed");
        worker.startFailure = failure;
        DigitalWorkerLifecycle lifecycle = new DigitalWorkerLifecycle(worker);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, lifecycle::start);

        assertEquals(failure, thrown.getCause());
        assertFalse(lifecycle.isRunning());
        assertEquals(0, worker.activeProcesses);
    }

    @Test
    void interruptedStopRestoresInterruptFlagAndClearsRunningState() throws Exception {
        StubWorkerControl worker = new StubWorkerControl();
        worker.stopInterrupted = true;
        DigitalWorkerLifecycle lifecycle = new DigitalWorkerLifecycle(worker);
        lifecycle.start();
        try {
            lifecycle.stop();
            assertTrue(Thread.currentThread().isInterrupted());
            assertFalse(lifecycle.isRunning());
            assertEquals(0, worker.activeProcesses);
        } finally {
            Thread.interrupted();
        }
    }

    private static final class StubWorkerControl implements DigitalWorkerLifecycle.WorkerControl {
        private int startCount;
        private int stopCount;
        private int activeProcesses;
        private Exception startFailure;
        private boolean stopInterrupted;

        @Override
        public void start() throws Exception {
            startCount++;
            if (startFailure != null) throw startFailure;
            activeProcesses++;
        }

        @Override
        public void stop() throws InterruptedException {
            stopCount++;
            activeProcesses = 0;
            if (stopInterrupted) throw new InterruptedException("interrupted");
        }
    }
}
