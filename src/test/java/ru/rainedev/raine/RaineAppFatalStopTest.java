package ru.rainedev.raine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Проверка асинхронного запуска остановки по фатальной ошибке. */
class RaineAppFatalStopTest {

    @Test
    void triggerFatalStopRunsOffCallingThreadOnNamedVirtualThread() throws InterruptedException {
        Thread caller = Thread.currentThread();
        AtomicBoolean triggered = new AtomicBoolean(false);
        AtomicReference<Thread> runner = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);

        RaineApp.triggerFatalStop(triggered, () -> {
            runner.set(Thread.currentThread());
            done.countDown();
        });

        assertTrue(done.await(5, TimeUnit.SECONDS), "фатальная остановка должна выполниться");
        assertNotSame(caller, runner.get(), "остановка не должна выполняться синхронно в потоке-инициаторе");
        assertTrue(runner.get().isVirtual(), "остановка должна запускаться в виртуальном потоке");
        assertEquals("rin-fatal-stop", runner.get().getName());
    }

    @Test
    void triggerFatalStopRunsOnlyOnceUnderConcurrentCalls() throws InterruptedException {
        AtomicBoolean triggered = new AtomicBoolean(false);
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        int threads = 16;

        List<Thread> callers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            callers.add(Thread.ofPlatform().start(() -> {
                try {
                    start.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                RaineApp.triggerFatalStop(triggered, () -> {
                    calls.incrementAndGet();
                    done.countDown();
                });
            }));
        }

        start.countDown();
        for (Thread caller : callers) {
            caller.join(5_000);
        }

        assertTrue(done.await(5, TimeUnit.SECONDS), "остановка должна запуститься ровно один раз");
        assertTrue(triggered.get());
        assertEquals(1, calls.get(), "параллельная волна фатальных ошибок не должна запускать остановку повторно");
    }
}
