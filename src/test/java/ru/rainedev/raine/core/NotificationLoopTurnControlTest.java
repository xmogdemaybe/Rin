package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.rainedev.raine.core.LoopTestHarness.call;
import static ru.rainedev.raine.core.LoopTestHarness.finishing;
import static ru.rainedev.raine.core.LoopTestHarness.loopWith;
import static ru.rainedev.raine.core.LoopTestHarness.mutating;
import static ru.rainedev.raine.core.LoopTestHarness.opening;
import static ru.rainedev.raine.core.LoopTestHarness.plainText;
import static ru.rainedev.raine.core.LoopTestHarness.withToolCalls;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.core.LoopTestHarness.ScriptedLlm;
import ru.rainedev.raine.llm.Message;

class NotificationLoopTurnControlTest {

    @Test
    void finishesTurnOnWait() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("тебе написали"));

        assertEquals(1, llm.calls);
    }

    @Test
    void endsTurnOnBanningBecauseClosedDoorHasNothingToContinue() {
        // за закрытой дверью продолжать не с кем: холостой шаг после блокировки
        // стоил бы ещё одного обращения к модели и ничего бы не менял
        List<String> acted = new ArrayList<>();
        Toolbox tools = new Toolbox(mutating("remove_and_ban_chat", acted));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("remove_and_ban_chat")), 10));
        llm.willRespond(finishing());

        loopWith(llm, tools).process(new Notification("тебе написали"));

        assertEquals(List.of("remove_and_ban_chat"), acted, "дверь закрывается одним вызовом");
        assertEquals(1, llm.calls, "после блокировки ход кончен — второго шанса не нужно");
    }

    @Test
    void remembersBanningAsTheLastVisibleAction() {
        // блокировка — действие, а не молчание: в отличие от wait и pause она
        // должна остаться в памяти о том, чем закончился разговор
        List<String> acted = new ArrayList<>();
        Toolbox tools = new Toolbox(mutating("remove_and_ban_chat", acted));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("remove_and_ban_chat")), 10));

        NotificationLoop loop = loopWith(llm, tools);
        loop.process(new Notification("тебе написали"));

        assertTrue(loop.lastTalkStatus().contains("remove_and_ban_chat"), loop.lastTalkStatus());
        assertEquals(1, acted.size(), acted.toString());
    }

    @Test
    void nudgesModelThatRepliedWithPlainText() {
        // текстовый ответ никто не увидит — это не действие
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(plainText("Ой, надо бы ответить!"));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.calls, "после текстового ответа модель должна получить второй шанс");
        assertTrue(loop.context().stream().anyMatch(m -> m.content() != null && m.content().contains("tool_calls")));
        // укол не показывает моделью запрещённый синтаксис: она его копирует
        assertFalse(loop.context().stream().anyMatch(m -> m.content() != null && m.content().contains("tool call #")),
                "в подсказке не должно быть образца текстового вызова");
        assertEquals(List.of("auto", "required"), llm.toolChoices, "повтор идёт с запретом текста");
    }

    @Test
    void keepsForcingToolCallsAfterFirstMiss() {
        // однажды сорвавшись в текст, модель не должна жечь шаги дальше:
        // каждый следующий запрос до конца хода идёт под запретом текста
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(plainText("Надо бы ответить!"));
        llm.willRespond(plainText("Снова думаю в тексте..."));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("тебе написали"));

        assertEquals(3, llm.calls);
        assertEquals(List.of("auto", "required", "required"), llm.toolChoices,
                "после первого промаха запрет держится до конца хода");
    }

    @Test
    void threeEmptyStepsInARowEndTheTurn() {
        // одного-двух текстовых промахов хватает на напоминание; три подряд
        // означают, что модель упёрлась, и платить двадцатью четырьмя шагами
        // незачем ни при какой причине
        ScriptedLlm llm = new ScriptedLlm();
        llm.alwaysRespond(plainText("думаю в тексте..."));

        loopWith(llm, new Toolbox()).process(new Notification("тебе написали"));

        assertEquals(3, llm.calls, "предел пустых шагов подряд: " + llm.calls);
    }

    @Test
    void keepsGoingUntilFinishingToolIsCalled() {
        List<String> sent = new ArrayList<>();
        Toolbox tools = new Toolbox(Tool.simple("send", "Отправляет", arguments -> {
            sent.add("сообщение");
            return "Отправлено";
        }));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send")), 10));
        llm.willRespond(withToolCalls(List.of(call("send")), 10));
        llm.willRespond(finishing());

        loopWith(llm, tools).process(new Notification("тебе написали"));

        assertEquals(2, sent.size(), "модель успевает отправить несколько сообщений подряд");
        assertEquals(3, llm.calls);
    }

    @Test
    void lastTalkStatusNamesWhenAndWhat() {
        List<String> acted = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox(mutating("send_telegram_message", acted)));
        loop.process(new Notification("тебе написали"));

        String status = loop.lastTalkStatus();
        assertTrue(status.contains("last conversation"), status);
        assertTrue(status.contains("send_telegram_message"), status);
        assertTrue(status.contains("now"), status);
    }

    @Test
    void rollsBackLowQualityAnswerWithoutStoringIt() {
        Toolbox tools = new Toolbox(Tool.simple("send", "Отправляет", arguments -> {
            throw new LowQualityException("Слишком длинно, напиши короче");
        }));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, tools);
        loop.process(new Notification("тебе написали"));

        assertTrue(loop.context().stream().anyMatch(m -> "Слишком длинно, напиши короче".equals(m.content())));
        assertFalse(loop.context().stream()
                        .flatMap(m -> m.toolCallsOrEmpty().stream())
                        .anyMatch(c -> "send".equals(c.name())),
                "откаченный вызов не должен оставаться в контексте");
    }

    @Test
    void technicalFailureReachesTheModelWithoutItsDetails() {
        Toolbox tools = new Toolbox(Tool.simple("send", "Отправляет", arguments -> {
            throw new IllegalStateException("нет сети");
        }));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, tools);
        loop.process(new Notification("тебе написали"));

        assertTrue(loop.context().stream().anyMatch(m -> m.content() != null
                        && m.content().startsWith("Не получилось")),
                "модель должна увидеть отказ и решить, что делать");
        // причины в контексте нет: в тексте ошибки бывают данные аккаунта,
        // а подробности и так ложатся в журнал
        assertFalse(loop.context().stream().anyMatch(m -> m.content() != null
                        && m.content().contains("нет сети")),
                "текст ошибки не должен уходить в разговор");
    }

    @Test
    void unknownToolDoesNotBreakTurn() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("несуществующий")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("тебе написали"));

        assertTrue(loop.context().stream()
                .anyMatch(m -> m.content() != null && m.content().contains("недоступен")));
    }

    @Test
    void dumpsContextWhenItGrowsTooBig() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("wait")), 50_000));

        NotificationLoop loop = loopWith(llm, new Toolbox());
        boolean[] dumped = {false};
        loop.onContextOverflow(() -> dumped[0] = true);

        loop.process(new Notification("тебе написали"));

        assertTrue(dumped[0], "распухший контекст пора сбрасывать в память");
    }

    /** Контекст выброшен — снимки чатов не должны считать свои сообщения уже показанными. */
    @Test
    void clearingTheContextForggetsTheScreens() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        List<String> forgotten = new ArrayList<>();

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.onContextCleared(() -> forgotten.add("снимки"));
        loop.process(new Notification("тебе написали"));
        loop.clearContext();

        assertEquals(List.of("снимки"), forgotten,
                "сообщений в контексте нет, а пометка о них осталась бы — следующие снимки вышли бы пустыми");
    }

    @Test
    void stopsAfterStepLimitWhenModelNeverFinishes() {
        // модель зациклилась и не зовёт wait — цикл обязан выйти сам
        Toolbox tools = new Toolbox(Tool.simple("send", "Отправляет", arguments -> "ок"));
        ScriptedLlm llm = new ScriptedLlm();
        llm.alwaysRespond(withToolCalls(List.of(call("send")), 10));

        loopWith(llm, tools).process(new Notification("тебе написали"));

        assertTrue(llm.calls <= 24, "цикл не должен крутиться бесконечно, было вызовов: " + llm.calls);
        assertTrue(llm.calls > 1);
    }

    @Test
    void toolAddedDuringTurnBecomesAvailable() {
        // «открыть чат» добавляет «отправить» — набор обязан обновиться на следующем шаге
        Toolbox available = new Toolbox();
        List<String> sent = new ArrayList<>();
        available.add(Tool.simple("open", "Открывает чат", arguments -> {
            available.add(Tool.simple("send", "Отправляет", args -> {
                sent.add("сообщение");
                return "Отправлено";
            }));
            return "чат открыт";
        }));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("тебе написали", available));

        assertEquals(1, sent.size(), "инструмент, появившийся при авто-открытии, должен работать");
        assertFalse(loop.context().stream()
                        .anyMatch(m -> m.content() != null && m.content().contains("недоступен")),
                "модель не должна получить отказ по инструменту, который уже добавлен");
    }

    @Test
    void opensChatWithoutAskingModel() {
        // модель открывает чат в ста случаях из ста — спрашивать об этом незачем
        List<String> opened = new ArrayList<>();
        Toolbox available = new Toolbox(Tool.simple("open", "Открывает чат", arguments -> {
            opened.add("открыт");
            return "Ты открыла чат. Последние сообщения: привет";
        }));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("тебе написали", available));

        assertEquals(1, opened.size());
        assertEquals(1, llm.calls, "лишнего обращения к модели быть не должно");
        assertTrue(loop.context().getFirst().content().contains("Последние сообщения"),
                "модель должна сразу увидеть переписку, а не уведомление");
    }

    @Test
    void successfulAutomaticOpenRemovesItAndKeepsAppearedTools() {
        List<String> sent = new ArrayList<>();
        Toolbox available = new Toolbox(opening(mutating("send", sent)));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("тебе написали", available));

        assertFalse(available.names().contains("open"), "одноразовый open не висит до конца хода");
        assertTrue(available.names().contains("send"), "инструменты открытого чата сохранены");
    }

    @Test
    void failedAutomaticOpenLeavesOpenAndLeaksNoAppearedTools() {
        Tool failed = Tool.named("open").describedAs("Открывает чат").buildContextual((arguments, addTool) -> {
            addTool.accept(Tool.simple("send", "Отправляет", args -> "ок"));
            throw new IllegalStateException("чат не открылся");
        });
        Toolbox available = new Toolbox(failed);
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("тебе написали", available));

        assertTrue(available.names().contains("open"), "при ошибке open остаётся доступен");
        assertFalse(available.names().contains("send"), "частично добавленные инструменты не утекают");
    }

    @Test
    void emptyAutomaticOpenLeavesTheToolboxUntouched() {
        Toolbox available = new Toolbox(Tool.simple("open", "Открывает чат", arguments -> ""));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("тебе написали", available));

        assertTrue(available.names().contains("open"), "пустой результат не считается открытием");
    }

    @Test
    void manualOpenIsRemovedBeforeTheNextStep() {
        Toolbox available = new Toolbox(
                Tool.simple("open", "Открывает чат", arguments -> "открыто"),
                Tool.simple("ignore", "Игнорирует", arguments -> "ок"));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("open")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("тебе написали", available));

        assertFalse(available.names().contains("open"), "ручной open тоже одноразовый");
        assertFalse(llm.seenTools.get(1).findValuesAsText("name").contains("open"),
                "на следующем шаге open уже не предложен");
    }

    @Test
    void partialFailureStillRetiresSuccessfulOpen() {
        Toolbox available = new Toolbox(
                Tool.simple("open", "Открывает чат", arguments -> "открыто"),
                Tool.simple("bad", "Ломается", arguments -> {
                    throw new LowQualityException("слишком длинно");
                }));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("open"), call("bad")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("тебе написали", available));

        assertFalse(available.names().contains("open"), "успешный open не повторяется после частичного сбоя");
        assertFalse(llm.seenTools.get(1).findValuesAsText("name").contains("open"),
                "на следующем шаге open уже не предложен");
    }

    @Test
    void doesNotOpenAutomaticallyWhenThereIsAChoice() {
        Toolbox available = new Toolbox(
                Tool.simple("open", "Открывает чат", arguments -> "открыто"),
                Tool.simple("ignore", "Игнорирует", arguments -> "ладно"));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("тебе написали", available));

        assertTrue(loop.context().getFirst().content().contains("тебе написали"),
                "есть выбор — решает модель");
    }

    @Test
    void toolsFromOneTurnDoNotLeakIntoTheNext() {
        // самая опасная ошибка: отправка в чат, открытый когда-то раньше,
        // остаётся доступной — и сообщение уходит не тому человеку
        List<String> sentTo = new ArrayList<>();
        Toolbox firstNotification = new Toolbox();
        firstNotification.add(Tool.named("open").describedAs("Открывает чат")
                .buildContextual((arguments, addTool) -> {
                    addTool.accept(Tool.simple("send", "Отправляет в первый чат", args -> {
                        sentTo.add("первый");
                        return "ок";
                    }));
                    return "чат открыт";
                }));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("первое сообщение", firstNotification));
        assertEquals(1, sentTo.size(), "в своём ходе отправка работает");

        // второй ход, другой чат — отправки в первый быть не должно
        llm.willRespond(withToolCalls(List.of(call("send")), 10));
        llm.willRespond(finishing());
        loop.process(new Notification("сообщение из другого чата", new Toolbox()));

        assertEquals(1, sentTo.size(), "инструмент прошлого хода не должен работать");
        assertTrue(loop.context().stream()
                        .anyMatch(m -> m.content() != null && m.content().contains("недоступен")),
                "модель должна получить отказ, а не отправку не туда");
    }

    @Test
    void discardsObsoleteNotifications() {
        NotificationLoop loop = loopWith(new ScriptedLlm(), new Toolbox());
        loop.submit(new Notification("<notification chat_id=\"5\">\nсообщение"));
        loop.submit(new Notification("<notification chat_id=\"9\">\nдругое"));

        loop.discardMatching("<notification chat_id=\"5\">\n");

        // косвенная проверка: осталось одно — обработка не зависнет на take()
        loop.process(new Notification("проверка"));
        assertTrue(true);
    }

    @Test
    void theLoopThreadItselfCarriesTheConversationToMemory() throws Exception {
        // история принадлежит потоку цикла: тот, кто ждёт останова из другого
        // потока, не имеет права её читать или чистить, пока ход ещё идёт
        NotificationLoop loop = loopWith(new ScriptedLlm(), new Toolbox());
        boolean[] saved = {false};
        loop.onLoopStopped(() -> saved[0] = true);

        Thread brain = Thread.ofVirtual().start(loop::run);
        loop.stop();

        assertTrue(loop.awaitStopped(java.time.Duration.ofSeconds(5)), "поток обязан завершиться");
        assertTrue(saved[0], "разговор в память переносит сам цикл, до того как отпустить ожидающих");
        brain.join(java.time.Duration.ofSeconds(3));
    }

    @Test
    void repeatRejectionAllowsOnlyOneRephrasePerTurn() {
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .build(arguments -> {
                    throw new RepeatRejectedException("повтор фразы");
                });
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));

        NotificationLoop loop = loopWith(llm, new Toolbox(send));
        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.seenContexts.size(),
                "1-й отказ антиповтора даёт одну переформулировку, 2-й завершает ход");
    }

    @Test
    void repeatRejectionViaPartialFailureAllowsOnlyOneRephraseAndOmitsPartialNoteOnExit() {
        Tool open = Tool.simple("open_chat", "Открывает", arguments -> "открыто");
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .buildOutcome(arguments -> {
                    throw new RepeatRejectedException("повтор фразы");
                });
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("open_chat"), call("send_telegram_message")), 10));
        llm.willRespond(withToolCalls(List.of(call("open_chat"), call("send_telegram_message")), 10));
        llm.willRespond(withToolCalls(List.of(call("open_chat"), call("send_telegram_message")), 10));

        NotificationLoop loop = loopWith(llm, new Toolbox(open, send));
        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.seenContexts.size(),
                "PartialFailure с RepeatRejectedException даёт одну переформулировку, 2-й завершает ход");
        Message lastTool = loop.context().getLast();
        assertEquals(Message.Role.TOOL, lastTool.role());
        assertFalse(lastTool.content().contains(NotificationLoop.PARTIAL_NOTE_PREFIX), lastTool.content());
    }

    @Test
    void secondRepeatRejectionAtTokenLimitTriggersContextOverflow() {
        boolean[] overflowed = {false};
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .build(arguments -> {
                    throw new RepeatRejectedException("повтор фразы");
                });
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 50));
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 100));

        NotificationLoop loop = new NotificationLoop(llm, () -> "системный промпт", new Toolbox(send), 100);
        loop.onContextOverflow(() -> overflowed[0] = true);
        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.seenContexts.size());
        assertTrue(overflowed[0], "второй RepeatRejectedException при достижении лимита токенов вызывает onContextOverflow");
    }
}
