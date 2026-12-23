package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

/** Проверки потокобезопасности ядра цикла уведомлений. */
class CoreConcurrencyTest {

    @Test
    void discardMatchingDoesNotLoseNotificationMovedByReleaseStranded() throws Exception {
        String tag = "<notification chat_id=\"77\">";
        StrandedQueue<TurnExecutor.Turn> stranded = new StrandedQueue<>();
        LinkedBlockingDeque<Notification> queue = new LinkedBlockingDeque<>();
        stranded.strand(new Notification(tag + "\nпривет", new Toolbox()), null);

        CountDownLatch enteredEnqueue = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread releaser = Thread.ofPlatform().start(() -> {
            try {
                stranded.releaseStranded(notification -> {
                    enteredEnqueue.countDown();
                    try {
                        if (!allowFinish.await(5, TimeUnit.SECONDS)) {
                            failure.compareAndSet(null, new AssertionError("allowFinish истёк"));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        failure.compareAndSet(null, e);
                    }
                    queue.addLast(notification);
                });
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });

        AtomicBoolean discardFinished = new AtomicBoolean(false);
        Thread discarder;
        try {
            assertTrue(enteredEnqueue.await(5, TimeUnit.SECONDS), "releaseStranded не дошёл до enqueue");

            CountDownLatch discardStarted = new CountDownLatch(1);
            discarder = Thread.ofPlatform().start(() -> {
                try {
                    discardStarted.countDown();
                    stranded.discardMatching(tag,
                            () -> queue.removeIf(notification -> notification.text().contains(tag)));
                    discardFinished.set(true);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });

            assertTrue(discardStarted.await(5, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (discarder.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            Thread.State state = discarder.getState();
            assertEquals(Thread.State.BLOCKED, state,
                    "discardMatching должен ждать освобождения strandedLock");
            assertFalse(discardFinished.get());
        } finally {
            allowFinish.countDown();
        }
        releaser.join(5_000);
        discarder.join(5_000);

        assertFalse(releaser.isAlive(), "поток releaseStranded не завершился");
        assertFalse(discarder.isAlive(), "поток discardMatching не завершился");
        assertNull(failure.get(), () -> "Неожиданная ошибка: " + failure.get());
        assertTrue(discardFinished.get());
        assertTrue(queue.isEmpty(), "уведомление не должно ускользнуть между releaseStranded и discardMatching");
        assertEquals(0, stranded.strandedCount());
    }

    @Test
    void concurrentContextSnapshotsDuringProcessAndClearNeverThrow() throws Exception {
        LlmClient instantFinishingLlm = new LlmClient() {
            @Override
            public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
                return LoopTestHarness.finishing();
            }

            @Override
            public double[] embedding(String input) {
                return new double[] {0};
            }
        };
        TurnExecutor turns = new TurnExecutor(
                instantFinishingLlm, () -> "системный промпт", new Toolbox(), 40_000, () -> false, d -> { });

        int writerIterations = 500;
        int readerThreads = 3;
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean writerDone = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread writer = Thread.ofPlatform().start(() -> {
            try {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                for (int i = 0; i < writerIterations && failure.get() == null; i++) {
                    turns.process(new Notification("сообщение #" + i, new Toolbox()));
                    if (i % 3 == 0) {
                        turns.clearContext();
                    }
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                writerDone.set(true);
            }
        });

        List<Thread> readers = new ArrayList<>();
        for (int r = 0; r < readerThreads; r++) {
            readers.add(Thread.ofPlatform().start(() -> {
                try {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    while (!writerDone.get() && failure.get() == null) {
                        List<Message> snapshot = turns.context();
                        if (snapshot == null) {
                            throw new AssertionError("context() вернул null");
                        }
                        for (Message message : snapshot) {
                            if (message == null) {
                                throw new AssertionError("context() содержит null-элемент");
                            }
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }));
        }

        start.countDown();
        writer.join(15_000);
        for (Thread reader : readers) {
            reader.join(15_000);
        }

        assertFalse(writer.isAlive(), "поток записи не завершился вовремя");
        for (Thread reader : readers) {
            assertFalse(reader.isAlive(), "поток чтения не завершился вовремя");
        }
        if (failure.get() != null) {
            fail("Гонка при чтении/записи TurnExecutor.context(): " + failure.get(), failure.get());
        }
    }

    @Test
    void stopFromAnotherThreadStopsWiredRest() throws Exception {
        CountDownLatch restStopped = new CountDownLatch(1);
        Rest rest = new Rest(new Random(1)) {
            @Override
            public void stop() {
                super.stop();
                restStopped.countDown();
            }
        };
        NotificationLoop loop = LoopTestHarness.loopWith(new LoopTestHarness.ScriptedLlm(), new Toolbox());
        loop.rest(rest);

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread stopper = Thread.ofPlatform().start(() -> {
            try {
                loop.stop();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        stopper.join(5_000);

        assertFalse(stopper.isAlive(), "поток остановки не завершился вовремя");
        assertNull(failure.get(), "stop() из другого потока не должен бросать исключений");
        assertTrue(restStopped.await(5, TimeUnit.SECONDS), "loop.stop() должен дойти до rest.stop()");
    }
}
