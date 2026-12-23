package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

class GracefulStopTest {

    /** Модель, которая отвечает долго — как настоящая. */
    private record SlowLlm(CountDownLatch started, Duration thinking) implements LlmClient {
        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            started.countDown();
            try {
                Thread.sleep(thinking);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Message answer = new Message(Message.Role.ASSISTANT, null,
                    List.of(new ToolCall("1", "function", new ToolCall.Function("wait", "{}"))), null, null);
            return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, answer, "stop")),
                    ChatResponse.Usage.EMPTY);
        }

        @Override
        public double[] embedding(String input) {
            return new double[] {1};
        }
    }

    private static Toolbox finishing() {
        return new Toolbox(Tool.simple("wait", "", arguments -> "ok"));
    }

    @Test
    void startedTurnIsAllowedToFinish() throws InterruptedException {
        // оборвать посреди хода — значит потерять разговор целиком:
        // он живёт в памяти до самой записи в дневник
        CountDownLatch thinking = new CountDownLatch(1);
        NotificationLoop loop = new NotificationLoop(
                new SlowLlm(thinking, Duration.ofMillis(300)), () -> "промпт", finishing(), 40_000);
        loop.idleCheck(Duration.ofMillis(20));

        Thread brain = Thread.ofVirtual().start(loop::run);
        loop.submit(new Notification("сообщение", finishing()));
        assertTrue(thinking.await(2, TimeUnit.SECONDS), "ход должен начаться");

        loop.stop();

        assertTrue(loop.awaitStopped(Duration.ofSeconds(5)), "должна закончить сама");
        assertTrue(loop.context().size() >= 2, "сказанное за ход остаётся на месте — его ещё сохранять");
        brain.interrupt();
    }

    @Test
    void stopWakesHerFromSilence() {
        NotificationLoop loop = new NotificationLoop(
                new SlowLlm(new CountDownLatch(1), Duration.ZERO), () -> "промпт", finishing(), 40_000);
        loop.idleCheck(Duration.ofMinutes(10));   // в тишине она ждала бы очень долго

        Thread brain = Thread.ofVirtual().start(loop::run);
        loop.stop();

        assertTrue(loop.awaitStopped(Duration.ofSeconds(5)), "ожидание должно прерваться сразу");
        brain.interrupt();
    }

    @AfterEach
    void clearFatalHandler() {
        Fatal.handler(null);
    }

    private static NotificationLoop loopWithStrandedNotification(CountDownLatch parked, AtomicBoolean throwFatal) {
        AtomicInteger attempts = new AtomicInteger();
        LlmClient llm = new LlmClient() {
            @Override
            public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
                if (throwFatal.get()) {
                    throw new IllegalStateException("FROZEN_METHOD_INVALID");
                }
                attempts.incrementAndGet();
                throw new UncheckedIOException(new IOException("сеть недоступна"));
            }

            @Override
            public double[] embedding(String input) {
                return new double[] {1};
            }
        };
        NotificationLoop loop = new NotificationLoop(llm, () -> "промпт", finishing(), 40_000);
        loop.retryPause(Duration.ZERO);
        loop.strandedProbePause(Duration.ofMinutes(10));
        loop.idleCheck(Duration.ofMinutes(10));
        loop.onNotificationFailed((notification, error) -> parked.countDown());
        return loop;
    }

    @Test
    void fatalExitInvokesOnLoopStoppedAndDrainsStrandedBeforeAwaitStoppedReturns() throws InterruptedException {
        CountDownLatch parked = new CountDownLatch(1);
        AtomicBoolean throwFatal = new AtomicBoolean(false);
        NotificationLoop loop = loopWithStrandedNotification(parked, throwFatal);

        List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch enteredDrain = new CountDownLatch(1);
        CountDownLatch allowDrain = new CountDownLatch(1);
        AtomicBoolean drainFinished = new AtomicBoolean(false);
        AtomicBoolean awaitResult = new AtomicBoolean(false);
        CountDownLatch stopperDone = new CountDownLatch(1);

        loop.onLoopStopped(() -> events.add("onLoopStopped"));
        loop.backToUnread(notification -> {
            events.add("backToUnread");
            enteredDrain.countDown();
            try {
                assertTrue(allowDrain.await(5, TimeUnit.SECONDS), "разрешение на завершение дренажа не пришло");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            drainFinished.set(true);
        });

        Fatal.handler(error -> Thread.ofVirtual().name("test-fatal-stop").start(() -> {
            loop.stop();
            awaitResult.set(loop.awaitStopped(Duration.ofSeconds(5)));
            stopperDone.countDown();
        }));

        Thread brain = Thread.ofVirtual().name("rin-brain").start(loop::run);
        loop.submit(new Notification("отложенное", finishing()));
        assertTrue(parked.await(5, TimeUnit.SECONDS), "уведомление должно оказаться в stranded");

        throwFatal.set(true);
        loop.submit(new Notification("фатальное", finishing()));

        assertTrue(enteredDrain.await(5, TimeUnit.SECONDS), "при фатальной ошибке должен начаться возврат отложенных чатов");
        assertFalse(loop.awaitStopped(Duration.ofMillis(100)),
                "awaitStopped не должен возвращаться до окончания abandonAllStranded");
        assertFalse(drainFinished.get());

        allowDrain.countDown();

        assertTrue(stopperDone.await(5, TimeUnit.SECONDS), "внешний поток остановки должен завершиться без deadlock");
        assertTrue(awaitResult.get(), "loop.awaitStopped должен вернуть true");
        assertTrue(drainFinished.get(), "abandonAllStranded должен завершиться до возврата awaitStopped");
        assertEquals(List.of("onLoopStopped", "backToUnread"), events,
                "при фатальной ошибке onLoopStopped должен выполниться до возврата отложенных чатов");
        brain.interrupt();
    }

    @Test
    void normalStopWaitsForStrandedDrainBeforeAwaitStoppedReturns() throws InterruptedException {
        CountDownLatch parked = new CountDownLatch(1);
        NotificationLoop loop = loopWithStrandedNotification(parked, new AtomicBoolean(false));

        CountDownLatch enteredDrain = new CountDownLatch(1);
        CountDownLatch allowDrain = new CountDownLatch(1);
        AtomicBoolean drainFinished = new AtomicBoolean(false);
        loop.backToUnread(notification -> {
            enteredDrain.countDown();
            // флаг прерывания уже выставлен, поэтому временно снимаем его, чтобы дождаться сигнала теста
            boolean wasInterrupted = Thread.interrupted();
            try {
                assertTrue(allowDrain.await(5, TimeUnit.SECONDS), "разрешение на завершение дренажа не пришло");
            } catch (InterruptedException e) {
                wasInterrupted = true;
                throw new IllegalStateException(e);
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            drainFinished.set(true);
        });

        Thread brain = Thread.ofVirtual().start(loop::run);
        loop.submit(new Notification("отложенное", finishing()));
        assertTrue(parked.await(5, TimeUnit.SECONDS), "уведомление должно оказаться в stranded");

        loop.stop();
        assertTrue(enteredDrain.await(5, TimeUnit.SECONDS), "при штатной остановке должен начаться возврат отложенных чатов");
        assertFalse(loop.awaitStopped(Duration.ofMillis(100)),
                "awaitStopped не должен возвращаться до окончания abandonAllStranded");
        assertFalse(drainFinished.get());

        allowDrain.countDown();
        assertTrue(loop.awaitStopped(Duration.ofSeconds(5)), "остановка должна завершиться после дренажа");
        assertTrue(drainFinished.get());
        brain.interrupt();
    }

    @Test
    void interruptStopWaitsForStrandedDrainBeforeAwaitStoppedReturns() throws InterruptedException {
        CountDownLatch parked = new CountDownLatch(1);
        NotificationLoop loop = loopWithStrandedNotification(parked, new AtomicBoolean(false));

        CountDownLatch enteredDrain = new CountDownLatch(1);
        CountDownLatch allowDrain = new CountDownLatch(1);
        AtomicBoolean drainFinished = new AtomicBoolean(false);
        loop.backToUnread(notification -> {
            enteredDrain.countDown();
            // флаг прерывания уже выставлен, поэтому временно снимаем его, чтобы дождаться сигнала теста
            boolean wasInterrupted = Thread.interrupted();
            try {
                assertTrue(allowDrain.await(5, TimeUnit.SECONDS), "разрешение на завершение дренажа не пришло");
            } catch (InterruptedException e) {
                wasInterrupted = true;
                throw new IllegalStateException(e);
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            drainFinished.set(true);
        });

        Thread brain = Thread.ofVirtual().start(loop::run);
        loop.submit(new Notification("отложенное", finishing()));
        assertTrue(parked.await(5, TimeUnit.SECONDS), "уведомление должно оказаться в stranded");

        brain.interrupt();
        assertTrue(enteredDrain.await(5, TimeUnit.SECONDS), "при прерывании должен начаться возврат отложенных чатов");
        assertFalse(loop.awaitStopped(Duration.ofMillis(100)),
                "awaitStopped не должен возвращаться до окончания abandonAllStranded");
        assertFalse(drainFinished.get());

        allowDrain.countDown();
        assertTrue(loop.awaitStopped(Duration.ofSeconds(5)), "остановка должна завершиться после дренажа");
        assertTrue(drainFinished.get());
    }
}
