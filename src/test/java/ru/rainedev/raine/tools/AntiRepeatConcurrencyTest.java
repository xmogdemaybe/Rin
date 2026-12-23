package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.core.RepeatRejectedException;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

class AntiRepeatConcurrencyTest {

    @Test
    void concurrentFirstCheckRejectsDuplicate() throws Exception {
        long chatId = 101L;
        CountDownLatch bothEmbedding = new CountDownLatch(2);
        LlmClient llm = new StubLlmClient() {
            @Override
            public double[] embedding(String input) {
                bothEmbedding.countDown();
                try {
                    if (!bothEmbedding.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Оба потока должны одновременно войти в embedding");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return new double[] {1, 0, 0};
            }
        };
        AntiRepeat antiRepeat = new AntiRepeat(llm, "ты повторяешься");

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Throwable> unexpected = new CopyOnWriteArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        antiRepeat.check(chatId, "одинаковый текст");
                        succeeded.incrementAndGet();
                    } catch (RepeatRejectedException expected) {
                        rejected.incrementAndGet();
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue(unexpected.isEmpty(), "Неожиданные ошибки: " + unexpected);
        assertEquals(1, succeeded.get(), "Ровно один поток должен пройти первую проверку");
        assertEquals(1, rejected.get(), "Второй поток с тем же текстом должен получить отказ");
    }

    @Test
    void concurrentRememberAndCheckAcrossManyChatsNeverCorruptsState() throws Exception {
        int threads = 4;
        int chatCount = AntiRepeat.MAX_CHATS * 2;
        int opsPerThread = 400;

        LlmClient llm = new StubLlmClient() {
            @Override
            public double[] embedding(String input) {
                int hash = input.hashCode();
                double x = (hash & 0xFF) + 1.0;
                double y = ((hash >>> 8) & 0xFF) + 1.0;
                double z = ((hash >>> 16) & 0xFF) + 1.0;
                return new double[] {x, y, z};
            }
        };
        AntiRepeat antiRepeat = new AntiRepeat(llm, "ты повторяешься");

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> unexpected = new CopyOnWriteArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int threadId = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            unexpected.add(new AssertionError("Не дождались общего старта"));
                            return;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        unexpected.add(e);
                        return;
                    }
                    for (int op = 0; op < opsPerThread; op++) {
                        long chatId = (long) ((threadId * 31 + op) % chatCount);
                        String text = "реплика-" + threadId + "-" + (op % 50);
                        try {
                            if ((op & 1) == 0) {
                                antiRepeat.remember(chatId, text);
                            } else {
                                antiRepeat.check(chatId, text);
                            }
                        } catch (RepeatRejectedException expected) {
                            // Повтор ожидаем при совпадении реплик в одном чате
                        } catch (Throwable error) {
                            unexpected.add(error);
                            return;
                        }
                    }
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS), "Все рабочие потоки должны быть готовы");
            start.countDown();

            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue(unexpected.isEmpty(), "Неожиданные ошибки при конкурентном доступе: " + unexpected);
    }

    @Test
    void embeddingCallDoesNotBlockOtherChats() throws Exception {
        long chatA = 1L;
        long chatB = 2L;
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        AtomicInteger fastCalls = new AtomicInteger();

        LlmClient llm = new StubLlmClient() {
            @Override
            public double[] embedding(String input) {
                if ("slow".equals(input)) {
                    slowEntered.countDown();
                    try {
                        if (!releaseSlow.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("Медленный вызов embedding не был отпущен");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                    return new double[] {1, 0, 0};
                }
                fastCalls.incrementAndGet();
                return new double[] {0, 1, 0};
            }
        };
        AntiRepeat antiRepeat = new AntiRepeat(llm, "ты повторяешься");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> slowFuture = pool.submit(() -> antiRepeat.remember(chatA, "slow"));

            assertTrue(slowEntered.await(5, TimeUnit.SECONDS), "Поток для chatA должен войти в embedding");

            antiRepeat.check(chatB, "fast");
            assertEquals(1, fastCalls.get(), "Проверка для chatB должна завершиться до отпускания chatA");
            assertEquals(1, releaseSlow.getCount(), "Блокировка chatA ещё не должна быть снята");

            releaseSlow.countDown();
            slowFuture.get(5, TimeUnit.SECONDS);
        } finally {
            releaseSlow.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void blankCheckDoesNotAllocateOrEvictExistingChats() {
        LlmClient llm = new StubLlmClient() {
            @Override
            public double[] embedding(String input) {
                return new double[] {1, 0, 0};
            }
        };
        AntiRepeat antiRepeat = new AntiRepeat(llm, "ты повторяешься");

        antiRepeat.remember(1L, "первая фраза");
        for (long chatId = 2L; chatId <= AntiRepeat.MAX_CHATS; chatId++) {
            antiRepeat.remember(chatId, "фраза-" + chatId);
        }

        antiRepeat.check(999L, "   ");
        antiRepeat.check(1000L, null);

        assertThrows(RepeatRejectedException.class, () -> antiRepeat.check(1L, "первая фраза"),
                "Пустые проверки по новым чатам не должны вытеснять существующий чат из LRU");
    }

    private abstract static class StubLlmClient implements LlmClient {
        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            throw new UnsupportedOperationException();
        }
    }
}
