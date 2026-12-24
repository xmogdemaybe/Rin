package ru.rainedev.raine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void closeGateSecondCallerWaitsUntilFirstFinishes() throws InterruptedException {
        RaineApp.CloseGate gate = new RaineApp.CloseGate();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch allowExit = new CountDownLatch(1);
        AtomicBoolean firstFinished = new AtomicBoolean(false);
        AtomicBoolean secondReturned = new AtomicBoolean(false);
        AtomicInteger runs = new AtomicInteger();

        Thread first = Thread.ofPlatform().start(() -> gate.runOnce(() -> {
            runs.incrementAndGet();
            entered.countDown();
            try {
                assertTrue(allowExit.await(5, TimeUnit.SECONDS), "разрешение на выход из close не пришло");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            firstFinished.set(true);
        }));

        assertTrue(entered.await(5, TimeUnit.SECONDS), "первый поток должен войти в закрытие");
        assertTrue(gate.isClosing(), "во время закрытия isClosing должен быть true");

        CountDownLatch secondEntered = new CountDownLatch(1);
        Thread second = Thread.ofPlatform().start(() -> {
            secondEntered.countDown();
            gate.runOnce(runs::incrementAndGet);
            secondReturned.set(true);
        });

        assertTrue(secondEntered.await(5, TimeUnit.SECONDS));
        assertFalse(second.join(java.time.Duration.ofMillis(100)),
                "второй поток должен ждать завершения первого закрытия");
        assertFalse(secondReturned.get());

        allowExit.countDown();
        first.join(5_000);
        second.join(5_000);

        assertTrue(firstFinished.get());
        assertTrue(secondReturned.get());
        assertEquals(1, runs.get(), "действие закрытия должно выполниться ровно один раз");
    }

    @Test
    void closeGateSecondCallerUnblocksWhenFirstThrows() throws InterruptedException {
        RaineApp.CloseGate gate = new RaineApp.CloseGate();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch allowThrow = new CountDownLatch(1);
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        AtomicBoolean secondReturned = new AtomicBoolean(false);
        AtomicInteger runs = new AtomicInteger();

        Thread first = Thread.ofPlatform().start(() -> {
            try {
                gate.runOnce(() -> {
                    runs.incrementAndGet();
                    entered.countDown();
                    try {
                        assertTrue(allowThrow.await(5, TimeUnit.SECONDS), "разрешение на выброс не пришло");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IllegalStateException("сбой закрытия");
                });
            } catch (RuntimeException e) {
                firstError.set(e);
            }
        });

        assertTrue(entered.await(5, TimeUnit.SECONDS));
        Thread second = Thread.ofPlatform().start(() -> {
            gate.runOnce(runs::incrementAndGet);
            secondReturned.set(true);
        });

        assertFalse(second.join(java.time.Duration.ofMillis(100)),
                "второй поток должен ждать, пока первый не выйдет с исключением");

        allowThrow.countDown();
        first.join(5_000);
        second.join(5_000);

        assertTrue(firstError.get() instanceof IllegalStateException);
        assertTrue(secondReturned.get(), "второй поток должен разблокироваться даже после исключения в первом");
        assertEquals(1, runs.get());
    }

    @Test
    void closeGateReentrantCallOnSameThreadReturnsImmediately() {
        RaineApp.CloseGate gate = new RaineApp.CloseGate();
        AtomicInteger runs = new AtomicInteger();

        gate.runOnce(() -> {
            runs.incrementAndGet();
            gate.runOnce(runs::incrementAndGet);
        });

        assertEquals(1, runs.get(), "повторный вход того же потока не должен блокироваться или дублировать закрытие");
        assertTrue(gate.isClosing());
    }

    @Test
    void closeGateInterruptedWaiterRestoresInterruptFlagAndReturns() throws InterruptedException {
        RaineApp.CloseGate gate = new RaineApp.CloseGate();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch allowExit = new CountDownLatch(1);
        AtomicBoolean waiterInterrupted = new AtomicBoolean(false);
        AtomicBoolean waiterReturned = new AtomicBoolean(false);

        Thread first = Thread.ofPlatform().start(() -> gate.runOnce(() -> {
            entered.countDown();
            try {
                allowExit.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));

        assertTrue(entered.await(5, TimeUnit.SECONDS));
        CountDownLatch waiterStarted = new CountDownLatch(1);
        Thread waiter = Thread.ofPlatform().start(() -> {
            waiterStarted.countDown();
            gate.runOnce(() -> {});
            waiterInterrupted.set(Thread.currentThread().isInterrupted());
            waiterReturned.set(true);
        });

        assertTrue(waiterStarted.await(5, TimeUnit.SECONDS));
        waiter.interrupt();
        waiter.join(5_000);

        assertTrue(waiterReturned.get(), "прерванный ожидающий поток должен выйти");
        assertTrue(waiterInterrupted.get(), "флаг прерывания ожидающего потока должен сохраниться");

        allowExit.countDown();
        first.join(5_000);
    }

    @Test
    void closeGatePropagatesExceptionToFirstCaller() {
        RaineApp.CloseGate gate = new RaineApp.CloseGate();
        assertThrows(IllegalStateException.class, () -> gate.runOnce(() -> {
            throw new IllegalStateException("ошибка");
        }));
        assertTrue(gate.isClosing());
    }
}
