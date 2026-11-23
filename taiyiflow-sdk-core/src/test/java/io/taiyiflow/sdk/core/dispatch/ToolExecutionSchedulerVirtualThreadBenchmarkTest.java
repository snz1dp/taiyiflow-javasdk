package io.taiyiflow.sdk.core.dispatch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opt-in load probe for R2.1. Run with {@code -Dtaiyiflow.scheduler.benchmark=true}; the number of
 * measured rounds can be changed with {@code -Dtaiyiflow.scheduler.benchmark.rounds=100}. Set
 * {@code -Dtaiyiflow.scheduler.benchmark.observationHoldMs=100} to lengthen each fully-active
 * round for external thread-dump capture.
 */
class ToolExecutionSchedulerVirtualThreadBenchmarkTest {
    private static final int CONCURRENCY = 512;

    @Test
    @EnabledIfSystemProperty(named = "taiyiflow.scheduler.benchmark", matches = "true")
    void benchmark512ConcurrentVirtualThreadToolCalls() throws Exception {
        int rounds = Integer.getInteger("taiyiflow.scheduler.benchmark.rounds", 20);
        assertTrue(rounds > 0, "benchmark rounds must be positive");

        long observationHoldMillis = Long.getLong(
                "taiyiflow.scheduler.benchmark.observationHoldMs", 0L);
        assertTrue(observationHoldMillis >= 0, "observation hold must not be negative");
        ch.qos.logback.classic.Logger schedulerLog = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(ToolExecutionScheduler.class);
        ch.qos.logback.classic.Level previousLevel = schedulerLog.getLevel();
        schedulerLog.setLevel(ch.qos.logback.classic.Level.OFF);
        ToolExecutionScheduler scheduler = new ToolExecutionScheduler(
                CONCURRENCY, CONCURRENCY, CONCURRENCY, Duration.ofSeconds(60));
        try (scheduler; ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            runRound(callers, scheduler, 0);
            int maximumActive = 0;
            long startedAt = System.nanoTime();
            for (int round = 0; round < rounds; round++) {
                maximumActive = Math.max(maximumActive,
                        runRound(callers, scheduler, observationHoldMillis));
            }
            long elapsedNanos = System.nanoTime() - startedAt;
            long calls = (long) CONCURRENCY * rounds;
            double elapsedMillis = elapsedNanos / 1_000_000.0;
            double throughput = calls * TimeUnit.SECONDS.toNanos(1) / (double) elapsedNanos;

            assertEquals(CONCURRENCY, maximumActive);
            assertEquals(0, scheduler.getRunningCount());
            assertEquals(0, scheduler.getQueuedCount());
            System.out.printf(
                    "SCHEDULER_BENCHMARK java=%s pid=%d concurrency=%d rounds=%d calls=%d "
                            + "elapsedMs=%.3f throughputCallsPerSec=%.3f maxActive=%d%n",
                    Runtime.version(), ProcessHandle.current().pid(), CONCURRENCY, rounds, calls,
                    elapsedMillis, throughput, maximumActive);
        } finally {
            schedulerLog.setLevel(previousLevel);
        }
    }

    private static int runRound(ExecutorService callers, ToolExecutionScheduler scheduler,
                                long observationHoldMillis) throws Exception {
        CyclicBarrier arrival = new CyclicBarrier(CONCURRENCY);
        CountDownLatch executionsStarted = new CountDownLatch(CONCURRENCY);
        CountDownLatch releaseExecutions = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximumActive = new AtomicInteger();
        List<Future<Void>> futures = new ArrayList<>(CONCURRENCY);
        try {
            for (int index = 0; index < CONCURRENCY; index++) {
                ToolExecutionContext context = ToolExecutionContext.builder(
                        "benchmark", "session-" + index % 16).build();
                futures.add(callers.submit(() -> {
                    arrival.await(30, TimeUnit.SECONDS);
                    scheduler.execute(context, () -> {
                        int current = active.incrementAndGet();
                        maximumActive.accumulateAndGet(current, Math::max);
                        executionsStarted.countDown();
                        try {
                            if (!releaseExecutions.await(30, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Timed out waiting to release tool call");
                            }
                            return null;
                        } finally {
                            active.decrementAndGet();
                        }
                    });
                    return null;
                }));
            }
            assertTrue(executionsStarted.await(30, TimeUnit.SECONDS),
                    "Not all 512 tool calls started concurrently");
            if (observationHoldMillis > 0) {
                Thread.sleep(observationHoldMillis);
            }
        } finally {
            releaseExecutions.countDown();
        }
        for (Future<Void> future : futures) {
            future.get(30, TimeUnit.SECONDS);
        }
        assertEquals(0, active.get());
        return maximumActive.get();
    }
}
