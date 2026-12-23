package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.rainedev.raine.core.LoopTestHarness.audienceSpy;
import static ru.rainedev.raine.core.LoopTestHarness.call;
import static ru.rainedev.raine.core.LoopTestHarness.finishing;
import static ru.rainedev.raine.core.LoopTestHarness.loopWith;
import static ru.rainedev.raine.core.LoopTestHarness.mutating;
import static ru.rainedev.raine.core.LoopTestHarness.plainText;
import static ru.rainedev.raine.core.LoopTestHarness.refused;
import static ru.rainedev.raine.core.LoopTestHarness.screenWithShelf;
import static ru.rainedev.raine.core.LoopTestHarness.withText;
import static ru.rainedev.raine.core.LoopTestHarness.withToolCalls;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.core.LoopTestHarness.RecallingMemory;
import ru.rainedev.raine.core.LoopTestHarness.RotatingMemory;
import ru.rainedev.raine.core.LoopTestHarness.ScriptedLlm;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.memory.Audience;
import ru.rainedev.raine.memory.Origin;
import ru.rainedev.raine.memory.Source;

class NotificationLoopRefusalAndMemoryTest {

    @Test
    void aContentFilterRefusalIsRetriedOnceAndThenEndsTheTurn() {
        // HTTP 200 с пустым ответом и finish_reason=content_filter — это отказ
        // входной безопасности, а не «модель поболтала». Утро 18.11: идентичный
        // промпт дал отказ в 09:31:48 и ответ в 09:32:47, поэтому одна вторая
        // попытка имеет смысл; дальше долбить — платить полным контекстом.
        ScriptedLlm llm = new ScriptedLlm();
        llm.alwaysRespond(refused());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.filterRetryPause(Duration.ofMillis(10));

        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.calls, "повтор ровно один: " + llm.calls);
    }

    @Test
    void aFilterRetryThatAnswersKeepsTheTurnAlive() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(refused());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.filterRetryPause(Duration.ofMillis(10));

        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.calls);
        assertTrue(loop.context().stream().anyMatch(message -> !message.toolCallsOrEmpty().isEmpty()),
                "ответ повтора — действие, а не выброшенный ответ: " + loop.context());
    }

    @Test
    void aRefusedTurnGivesItsDiaryPagesBackToMemory() {
        // вклейка легла в сообщение, модель на неё не ответила ничего: страницы
        // остались бы лежать мёртвым грузом и считать себя показанными
        ScriptedLlm llm = new ScriptedLlm();
        llm.alwaysRespond(refused());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.filterRetryPause(Duration.ofMillis(10));
        RecallingMemory memory = new RecallingMemory();
        loop.memory(memory);

        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.calls, "ход с повтором: " + llm.calls);
        String first = loop.context().getFirst().content();
        assertFalse(first.contains("your_diary_page"), "вклейка снята: " + first);
        assertTrue(first.contains("тебе написали"), "реплика осталась: " + first);
        assertTrue(memory.injected.isEmpty(), "страницы вернулись в выборку: " + memory.injected);
    }

    @Test
    void aRefusedImpulseIsRolledBackByTheImpulseUndoAlone() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.alwaysRespond(refused());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.filterRetryPause(Duration.ofMillis(10));
        RecallingMemory memory = new RecallingMemory();
        loop.memory(memory);
        boolean[] undone = {false};
        loop.idleImpulseSnapshot(() -> () -> undone[0] = true);
        int before = loop.context().size();

        loop.process(new Notification("порыв в никуда").onOwnInitiative());

        assertTrue(undone[0], "отметки снимаются штатным откатом порыва");
        assertEquals(before, loop.context().size(), "порыв убран целиком, включая вклейку");
        assertEquals(2, llm.calls, "на порыве тоже сделан ровно один повтор: " + llm.calls);
    }

    @Test
    void aFilterRefusalAfterAnActionIsNotRetried() {
        // повтор сделан только на шаге 0: дальше «последние три сообщения» —
        // уже её собственные вызовы, и вердикт по тому же тексту не меняется
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(refused());
        llm.willRespond(refused());
        List<String> acted = new ArrayList<>();
        NotificationLoop loop = loopWith(llm, new Toolbox(mutating("send_telegram_message", acted)));
        loop.filterRetryPause(Duration.ofMillis(10));

        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.calls, "шаг 0 — действие, шаг 1 — отказ без повтора: " + llm.calls);
        assertEquals(List.of("send_telegram_message"), acted);
    }

    @Test
    void theFilterRetryGoesWithoutTheGluedDiaryPages() {
        // повтор дословно того же запроса фильтр забраковал дважды (21 679 токенов
        // дважды подряд) — вклейка памяти единственное, что этот ход принёс сам
        ScriptedLlm llm = new ScriptedLlm();
        llm.alwaysRespond(refused());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.filterRetryPause(Duration.ofMillis(10));
        RecallingMemory memory = new RecallingMemory();
        loop.memory(memory);

        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.calls);
        String first = llm.seenContexts.get(0).getFirst().content();
        String second = llm.seenContexts.get(1).getFirst().content();
        assertTrue(first.contains("your_diary_page"), "первый запрос шёл со вклейкой: " + first);
        assertFalse(second.contains("your_diary_page"), "повтор — без неё: " + second);
        assertTrue(second.contains("тебе написали"), "слова человека на месте: " + second);
        assertTrue(memory.injected.isEmpty(), "страницы вернулись в выборку: " + memory.injected);
    }

    @Test
    void anIdleImpulseDropsThePagesBeforeItsRetryAndStillRollsBack() {
        // страж «порыв откатывает историю сам» мешал снять вклейку до повтора;
        // без него откат порыва должен работать так же чисто
        ScriptedLlm llm = new ScriptedLlm();
        llm.alwaysRespond(refused());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.filterRetryPause(Duration.ofMillis(10));
        RecallingMemory memory = new RecallingMemory();
        loop.memory(memory);
        boolean[] undone = {false};
        loop.idleImpulseSnapshot(() -> () -> undone[0] = true);
        int before = loop.context().size();

        loop.process(new Notification("порыв в никуда").onOwnInitiative());

        assertEquals(2, llm.calls, "на порыве тоже сделан один повтор: " + llm.calls);
        assertTrue(llm.seenContexts.get(0).stream()
                .anyMatch(m -> String.valueOf(m.content()).contains("your_diary_page")),
                "первый запрос был со вклейкой: " + llm.seenContexts.get(0));
        assertTrue(llm.seenContexts.get(1).stream()
                .noneMatch(m -> String.valueOf(m.content()).contains("your_diary_page")),
                "повтор ушёл без вклейки: " + llm.seenContexts.get(1));
        assertEquals(before, loop.context().size(), "холостой порыв откатан целиком");
        assertTrue(undone[0], "отметки за его пределами сняты");
        assertTrue(memory.injected.isEmpty(), "вспомненное вернулось в выборку: " + memory.injected);
    }

    @Test
    void pagesReadOnPreviousTurnsStayInHistory() {
        // префикс запроса append-only: прочитанная страница остаётся в истории,
        // пока контекст не сбросит планировщик переполнения
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        RotatingMemory memory = new RotatingMemory();
        loop.memory(memory);

        loop.process(new Notification("первый ход", screenWithShelf("прежняя")));
        loop.process(new Notification("второй ход", screenWithShelf("свежая")));

        List<String> pages = loop.context().stream()
                .map(m -> String.valueOf(m.content()))
                .filter(t -> t.contains("your_diary_page"))
                .toList();
        assertEquals(2, pages.size(), "страницы обоих ходов остаются в префиксе: " + loop.context());
        assertEquals(2, withText(loop.context(), "</your_diary_page>"), loop.context().toString());
        assertTrue(pages.getFirst().contains("страница номер 1"), pages.getFirst());
        assertTrue(pages.getLast().contains("страница номер 2"), pages.getLast());
        assertEquals(0, memory.restores, "прочитанное не возвращается в выборку: " + memory.injected);
        assertEquals(Set.of(1L, 2L), memory.injected);
    }

    @Test
    void aRefusedTurnKeepsPagesFromEarlierTurns() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.alwaysRespond(refused());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.filterRetryPause(Duration.ofMillis(10));
        RotatingMemory memory = new RotatingMemory();
        loop.memory(memory);

        loop.process(new Notification("первый ход", screenWithShelf("прежняя")));
        List<Message> before = loop.context();
        loop.process(new Notification("второй ход", screenWithShelf("свежая")));

        List<Message> after = loop.context();
        assertEquals(before, after.subList(0, before.size()), "отказ не переписывает прежний префикс");
        assertEquals(1, withText(after, "</your_diary_page>"),
                "страница первого хода остаётся, страница отказа снята: " + after);
        assertEquals(1, memory.restores, "откатился только текущий ход: " + memory.restores);
        assertEquals(Set.of(1L), memory.injected, "страница первого хода считает себя прочитанной: " + memory.injected);
    }

    @Test
    void doesNotDigIntoMemoryRightAfterSendingMessage() {
        // воспоминания между репликами сбивают мысль: вместо связного ответа
        // получается поток случайных фактов
        List<String> recallMoments = new ArrayList<>();
        Toolbox tools = new Toolbox(Tool.simple("send_telegram_message", "Отправляет", arguments -> "ок"));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, tools);
        loop.memory((ctx, audience) -> {
            recallMoments.add("вспомнила");
            return "";
        });

        loop.process(new Notification("тебе написали"));

        assertEquals(1, recallMoments.size(),
                "память поднимается один раз в начале хода, а не после каждого сообщения");
    }

    @Test
    void recallsMemoryBeforeAnsweringAndPutsItBeforeNotification() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.memory((ctx, audience) -> "<your_diary_page>вы ездили на Байкал</your_diary_page>\n");

        loop.process(new Notification("тебе написали"));

        String firstMessage = loop.context().getFirst().content();
        assertTrue(firstMessage.startsWith("<your_diary_page>"), firstMessage);
        assertTrue(firstMessage.contains("тебе написали"), "уведомление должно остаться на месте");
    }

    @Test
    void thePersonOfTheTurnReachesTheSystemPrompt() {
        // доверие меняет тон: на ходу разговора она знает, кому отвечает
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());

        List<Long> asked = new ArrayList<>();
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.aboutPerson(id -> {
            asked.add(id);
            return id == 0 ? "" : "<about id=%d>".formatted(id);
        });

        loop.process(new Notification("сообщение от человека").about(777));
        loop.process(new Notification("служебное событие"));

        assertEquals(List.of(777L, 0L), asked, "каждый ход спрашивает про своего человека");
        assertTrue(llm.seenPrompts.getFirst().contains("<about id=777>"), llm.seenPrompts.getFirst());
        assertFalse(llm.seenPrompts.getLast().contains("<about"),
                "событие не про человека — и дописки про человека нет");
        assertTrue(loop.context().stream().allMatch(m -> m.content() == null || !m.content().contains("<about")),
                "дописка живёт в промпте, а не в контексте: в пересказ для дневника ей не надо");
    }

    @Test
    void theContextRemembersTheStrictestChatItSaw() {
        // разговор ещё не сохранён, а в контексте уже чужая личка и личка
        // владельца: метка одна на запись, значит берётся самая строгая
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.chatOrigin(id -> id == 1 ? new Origin(id, Source.OWNER_DM) : new Origin(id, Source.GROUP));

        loop.process(new Notification("сообщение из группы").from(2));
        assertEquals(new Origin(2, Source.GROUP), loop.contextOrigin());

        loop.process(new Notification("сообщение от владельца").from(1));
        assertEquals(new Origin(1, Source.OWNER_DM), loop.contextOrigin(),
                "в несохранённом контексте есть личка владельца — общим он стать не должен");

        loop.process(new Notification("и снова из группы").from(2));
        assertEquals(new Origin(1, Source.OWNER_DM), loop.contextOrigin(),
                "более открытый чат не вправе смягчать метку несохранённого разговора");
    }

    @Test
    void aSavedConversationStartsWithACleanLabel() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.chatOrigin(id -> new Origin(id, Source.OWNER_DM));
        loop.process(new Notification("сообщение от владельца").from(1));
        assertEquals(new Origin(1, Source.OWNER_DM), loop.contextOrigin());

        loop.clearContext();

        assertEquals(Origin.GENERAL, loop.contextOrigin(),
                "разговор записан — следующему его метка достаться не должна");
    }

    @Test
    void aChatOpenedDuringTheTurnCountsToo() {
        // открытый ею чат ложится в контекст целиком: для памяти это тот же
        // разговор, что и входящее сообщение, и метку он обязан дать свою
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("open")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        Toolbox openedChat = new Toolbox();
        openedChat.add(Tool.named("open").describedAs("Открывает чат")
                .buildContextual((arguments, addTool) -> {
                    loop.noteOrigin(new Origin(1, Source.OWNER_DM));
                    return "чат открыт";
                }));

        loop.process(new Notification("ночной порыв", openedChat));

        assertEquals(new Origin(1, Source.OWNER_DM), loop.contextOrigin(),
                "чат, открытый в середине хода, тоже часть этого разговора");
    }

    @Test
    void anEventThatCameFromNoChatIsNotAttributed() {
        // ночное размышление или напоминание приходят не из переписки:
        // приписать их чужой личке значит спрятать от самой себя
        List<Long> asked = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.chatOrigin(id -> {
            asked.add(id);
            return new Origin(id, Source.OWNER_DM);
        });

        loop.process(new Notification("служебное событие"));

        assertTrue(asked.isEmpty(), "спрашивать про чат нечего — его нет");
        assertEquals(Origin.GENERAL, loop.contextOrigin());
    }

    @Test
    void memoryIsAnsweredToTheChatThatAsked() {
        // подмешивание ищет не по тексту: один и тот же вопрос в разных чатах
        // даёт разную выдачу, и кто именно спросил надо передать в память
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        List<Audience> seen = audienceSpy(loop);
        loop.chatOrigin(id -> new Origin(id, Source.GROUP));
        loop.trustOf(id -> id == 555 ? 3 : 0);

        loop.process(new Notification("сообщение из группы").about(555).from(2));

        assertEquals(List.of(new Audience(2, 3, false)), seen, "зритель — этот чат с этим доверием");
    }

    @Test
    void theOwnerChatIsMarkedAsTheOwners() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        List<Audience> seen = audienceSpy(loop);
        loop.chatOrigin(id -> new Origin(id, Source.OWNER_DM));
        loop.trustOf(id -> 0);

        loop.process(new Notification("личное сообщение").about(1).from(1));

        assertEquals(List.of(new Audience(1, 0, true)), seen,
                "в своей личке ей открываются и то, что рассказывали другие");
    }

    @Test
    void anEventAboutAPersonWithNoChatIsSeenByThatPerson() {
        // событие о человеке, но не из его чата (например, напоминание из
        // планировщика): зрителем всё равно он, раз доверие меряют по нему
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        List<Audience> seen = audienceSpy(loop);
        loop.trustOf(id -> id == 555 ? 3 : 0);

        loop.process(new Notification("напоминание о человеке").about(555));

        assertEquals(List.of(new Audience(555, 3, false)), seen,
                "без адреса чата оставался бы ноль — и показывать ему было бы нечего");
    }

    @Test
    void anImpulseThatCameFromNoChatHasNoAudience() {
        // зритель считается заново на каждый ход: вчерашняя личка владельца не
        // должна протаскивать его права в служебное событие без адреса
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        List<Audience> seen = audienceSpy(loop);
        loop.chatOrigin(id -> new Origin(id, Source.OWNER_DM));

        loop.process(new Notification("личное сообщение").about(1).from(1));
        loop.process(new Notification("служебное событие"));

        assertEquals(List.of(new Audience(1, 0, true), Audience.STRANGER), seen,
                "без адреса зрителя нет — и такому ходу остаётся только общее");
    }

    /**
     * Ход 21:11: стикер, три реакции, подписка — и после каждого шага память
     * поднималась заново, потому что «последние три сообщения» уже состоят из
     * ответов тулз. Итог того хода — 112 077 токенов на одну реакцию.
     */
    @Test
    void memoryIsAskedOnceEvenWhenTheTurnRunsSeveralTools() {
        List<String> moments = new ArrayList<>();
        Toolbox tools = new Toolbox(
                Tool.simple("sticker_send", "Отправляет стикер", arguments -> "Sticker sent."),
                Tool.simple("react_with_emoji", "Ставит реакцию", arguments -> "Reaction added."),
                Tool.simple("join_channel", "Подписывается", arguments -> "Joined."));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("sticker_send")), 10));
        llm.willRespond(withToolCalls(List.of(call("react_with_emoji")), 10));
        llm.willRespond(withToolCalls(List.of(call("join_channel")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, tools);
        loop.memory((ctx, audience) -> {
            moments.add("вспомнила");
            return "";
        });

        loop.process(new Notification("тебе написали"));

        assertEquals(1, moments.size(),
                "память поднимается один раз за ход, а не после каждого инструмента: " + moments);
    }

    /** Тот же шаг 1, но без действия: пинк цикла «только вызов инструментов» тоже не поводы вспоминать. */
    @Test
    void theToolNudgeDoesNotBringMemoryBack() {
        List<String> moments = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(plainText("просто текст без вызова"));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.memory((ctx, audience) -> {
            moments.add("вспомнила");
            return "";
        });

        loop.process(new Notification("тебе написали"));

        assertEquals(1, moments.size(), "на шаге 1 последним стоит подсказка цикла: " + moments);
    }

    /** Откат ответа низкого качества дописывает в контекст реплику цикла — тот же случай. */
    @Test
    void theLowQualityRollbackDoesNotBringMemoryBack() {
        List<String> moments = new ArrayList<>();
        Toolbox tools = new Toolbox(Tool.simple("send_telegram_message", "Отправляет", arguments -> {
            throw new LowQualityException("слишком длинно, напиши короче");
        }));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, tools);
        loop.memory((ctx, audience) -> {
            moments.add("вспомнила");
            return "";
        });

        loop.process(new Notification("тебе написали"));

        assertEquals(1, moments.size(), "после отката память не возвращается: " + moments);
    }

    /** В 17:19:53 страницы дневника вклеились в ответ тулзы, и настоящий ответ уехал в конец пяти килобайт. */
    @Test
    void memoryNeverGoesInsideAToolResultOrHerOwnLine() {
        assertEquals(-1, NotificationLoop.recallTarget(List.of()), "пустой контекст — подмешивать некуда");
        assertEquals(0, NotificationLoop.recallTarget(List.of(Message.user("тебе написали"))));
        assertEquals(-1, NotificationLoop.recallTarget(List.of(
                Message.user("тебе написали"), Message.toolResult("call-1", "Sticker sent."))),
                "память не прячет ответ инструмента");
        assertEquals(-1, NotificationLoop.recallTarget(List.of(Message.assistant("- thought: ок"))),
                "и не вклеивается в её же реплику");
    }
}
