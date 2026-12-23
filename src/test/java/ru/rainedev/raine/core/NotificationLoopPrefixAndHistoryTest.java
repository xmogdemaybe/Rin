package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.rainedev.raine.core.LoopTestHarness.call;
import static ru.rainedev.raine.core.LoopTestHarness.draftOf;
import static ru.rainedev.raine.core.LoopTestHarness.finishing;
import static ru.rainedev.raine.core.LoopTestHarness.loopWith;
import static ru.rainedev.raine.core.LoopTestHarness.pingOf;
import static ru.rainedev.raine.core.LoopTestHarness.plainText;
import static ru.rainedev.raine.core.LoopTestHarness.refused;
import static ru.rainedev.raine.core.LoopTestHarness.screen;
import static ru.rainedev.raine.core.LoopTestHarness.screenWithShelf;
import static ru.rainedev.raine.core.LoopTestHarness.servedStep;
import static ru.rainedev.raine.core.LoopTestHarness.withText;
import static ru.rainedev.raine.core.LoopTestHarness.withToolCalls;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.core.LoopTestHarness.RotatingMemory;
import ru.rainedev.raine.core.LoopTestHarness.ScriptedLlm;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.phone.ScreenMarkup;

class NotificationLoopPrefixAndHistoryTest {

    @Test
    void onlyOneCopyOfAnUnchangedShelfEntersTheContext() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("первое уведомление", screenWithShelf("прежняя")));
        List<Message> before = loop.context();
        loop.process(new Notification("второе уведомление", screenWithShelf("свежая")));

        List<Message> after = loop.context();
        assertEquals(before, after.subList(0, before.size()), "префикс между ходами не переписывается");
        List<String> shelves = after.stream()
                .map(Message::content)
                .filter(ScreenMarkup::hasShelf)
                .toList();
        assertEquals(1, shelves.size(), "одинаковая полка не дублируется: " + after);
        assertTrue(shelves.getFirst().contains("прежняя"), "остаётся первая копия: " + shelves);
        Message secondScreen = after.stream()
                .filter(message -> message.role() == Message.Role.USER)
                .filter(message -> String.valueOf(message.content()).contains("свежая"))
                .findFirst().orElseThrow();
        assertFalse(ScreenMarkup.hasShelf(secondScreen.content()), "из свежего снимка одинаковая полка вырезана");
    }

    @Test
    void aChangedShelfIsKeptWithoutRewritingThePrefix() {
        Toolbox first = new Toolbox(Tool.simple("open", "Открывает чат", arguments -> screen("1")));
        Toolbox second = new Toolbox(Tool.simple("open", "Открывает чат", arguments -> screen("2")));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("первый ход", first));
        List<Message> before = loop.context();
        loop.process(new Notification("второй ход", second));

        List<Message> after = loop.context();
        assertEquals(before, after.subList(0, before.size()), "старый снимок остаётся байт-в-байт");
        assertEquals(2, after.stream().filter(message -> ScreenMarkup.hasShelf(message.content())).count(),
                "изменившаяся полка сохраняется рядом с прежней: " + after);
        assertTrue(after.stream().anyMatch(message -> String.valueOf(message.content()).contains("sticker_id=\"2\"")),
                "новая полка не потеряна: " + after);
    }

    @Test
    void aRepeatedShelfInAToolResultIsCutOnlyFromTheIncomingMessage() {
        String shelf = "<favourite_stickers>\n  - sticker_id=\"1\" emoji=\"❤️\": Chibi anime character.\n</favourite_stickers>";
        Toolbox tools = new Toolbox(Tool.simple("screen", "Показывает снимок", arguments -> shelf));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("screen")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, tools);

        loop.process(new Notification("тебе написали\n" + shelf));

        List<Message> first = llm.seenContexts.getFirst();
        List<Message> second = llm.seenContexts.get(1);
        assertEquals(first, second.subList(0, first.size()), "префикс внутри хода не переписывается");
        assertTrue(ScreenMarkup.hasShelf(first.getFirst().content()), "полка в отправленном сообщении остаётся");
        Message result = loop.context().stream()
                .filter(message -> message.role() == Message.Role.TOOL)
                .filter(message -> "call_screen".equals(message.toolCallId()))
                .findFirst().orElseThrow();
        assertFalse(ScreenMarkup.hasShelf(result.content()), "одинаковая полка вырезана только из результата тулзы");
    }

    @Test
    void aRepeatedShelfInAPartialResultDoesNotRewriteTheSentPrefix() {
        String shelf = "<favourite_stickers>\n  - sticker_id=\"1\" emoji=\"❤️\": Chibi anime character.\n</favourite_stickers>";
        Toolbox tools = new Toolbox(
                Tool.simple("screen", "Показывает снимок", arguments -> shelf),
                Tool.simple("bad", "Ломается", arguments -> {
                    throw new LowQualityException("слишком длинно");
                }));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("screen"), call("bad")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, tools);

        loop.process(new Notification("тебе написали\n" + shelf));

        List<Message> first = llm.seenContexts.getFirst();
        List<Message> second = llm.seenContexts.get(1);
        assertEquals(first, second.subList(0, first.size()), "частичный отказ не трогает отправленный префикс");
        Message result = loop.context().stream()
                .filter(message -> message.role() == Message.Role.TOOL)
                .filter(message -> "call_screen".equals(message.toolCallId()))
                .findFirst().orElseThrow();
        assertFalse(ScreenMarkup.hasShelf(result.content()), "полка вырезана из успешного частичного результата");
    }

    @Test
    void servedPingsStayInHistoryWithoutChangingItsPrefix() {
        String ping = NotificationLoop.serviceInsertions().getFirst();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(plainText("- thought: надо ответить.\n- intention: послать привет."));
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("первый ход", screenWithShelf("прежняя")));
        List<Message> before = loop.context();
        assertTrue(before.stream().anyMatch(m -> String.valueOf(m.content()).startsWith(ping)),
                "промах шага 0 оставил пинк: " + loop.context());

        loop.process(new Notification("второй ход", screenWithShelf("свежая")));
        List<Message> after = loop.context();
        assertEquals(before, after.subList(0, before.size()), "пинг не удаляется и не сдвигает префикс");
        assertEquals(1, after.stream().filter(m -> String.valueOf(m.content()).startsWith(ping)).count(),
                "пинг остаётся в истории: " + after);
    }

    /**
     * Черновик промаха шага 0 остаётся в истории ради шага 1, но на входе
     * следующего хода уходит вместе со своим пинком. Поодиночке они разъезжаются
     * в два ответа модели подряд — не то, что модель видела шаг назад.
     */
    @Test
    void aDraftAndItsPingStayInHistoryWithoutChangingPositions() {
        String draft = "- thought: надо ответить.\n- intention: поставить реакцию на его арт.";
        String ping = NotificationLoop.serviceInsertions().getFirst();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(plainText(draft));    // ход 1, шаг 0 — промах
        llm.willRespond(finishing());         // ход 1, шаг 1
        llm.willRespond(finishing());         // ход 2, шаг 0
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("первый ход", screenWithShelf("прежняя")));
        List<Message> during = loop.context();
        assertTrue(during.stream().anyMatch(m -> String.valueOf(m.content()).startsWith(ping)),
                "внутри хода пинк на месте: " + during);
        assertTrue(during.stream().anyMatch(m -> m.role() == Message.Role.ASSISTANT
                        && String.valueOf(m.content()).contains("- intention: поставить реакцию")),
                "и черновик рядом с ним: " + during);

        loop.process(new Notification("второй ход", screenWithShelf("свежая")));
        List<Message> after = loop.context();
        assertEquals(during, after.subList(0, during.size()), "пара не удаляется и не сдвигает позиции");
        assertTrue(after.stream().anyMatch(m -> String.valueOf(m.content()).startsWith(ping)),
                "пинг на месте: " + after);
        assertTrue(after.stream().anyMatch(m -> String.valueOf(m.content()).contains("- intention: поставить реакцию")),
                "черновик остаётся рядом с пингом: " + after);
        for (int i = 1; i < after.size(); i++) {
            assertFalse(after.get(i - 1).role() == Message.Role.ASSISTANT
                            && after.get(i).role() == Message.Role.ASSISTANT,
                    "двух ответов модели подряд не осталось, индексы " + (i - 1) + " и " + i + ": " + after);
        }
        assertTrue(after.stream().anyMatch(m -> !m.toolCallsOrEmpty().isEmpty()),
                "исполненный шаг 1 с вызовами остаётся в истории: " + after);
    }

    /**
     * Пара в хвосте остаётся на прежних позициях и не ломает следующий ход.
     */
    @Test
    void aPairLeftAtTheEndDoesNotChangeTheNextTurnPrefix() {
        String draft = "- thought: он прощается.\n- intention: пожелать спокойной ночи.";
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(plainText(draft));    // ход 1, шаг 0 — промах: черновик + пинк
        llm.willRespond(refused());           // ход 1, шаг 1 — вердикт, ход прекращён
        llm.willRespond(finishing());         // ход 2, шаг 0
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("первый ход", screenWithShelf("прежняя")));
        List<Message> tail = loop.context();
        int last = tail.size() - 1;
        assertTrue(tail.get(last).content() != null
                        && tail.get(last).content().startsWith(NotificationLoop.serviceInsertions().getFirst()),
                "пинк — последнее сообщение истории: " + tail);
        assertTrue(tail.get(last - 1).role() == Message.Role.ASSISTANT
                        && tail.get(last - 1).toolCallsOrEmpty().isEmpty(),
                "перед ним — черновик без вызовов: " + tail);

        loop.process(new Notification("второй ход", screenWithShelf("свежая")));

        assertEquals(3, llm.calls, "второй ход дошёл до модели: " + llm.calls);
        List<Message> after = loop.context();
        assertEquals(tail, after.subList(0, tail.size()), "хвостовая пара остаётся на прежних позициях");
        assertTrue(after.stream().anyMatch(m -> String.valueOf(m.content())
                        .startsWith(NotificationLoop.serviceInsertions().getFirst())),
                "пинг остаётся: " + after);
        assertTrue(after.stream().anyMatch(m -> String.valueOf(m.content())
                        .contains("- intention: пожелать спокойной ночи")),
                "черновик тоже остаётся: " + after);
    }

    /** Все формы подряд идущих пар убираются за один проход, без сирот. */
    @Test
    void consecutivePairsLeaveNoOrphanAndNoIndexWalksOffTheList() {
        Message screen = Message.user("снимок чата");
        assertEquals(List.of(screen),
                NotificationLoop.withoutServedPings(List.of(screen, draftOf("а"), pingOf())),
                "пара в хвосте");
        assertEquals(List.of(),
                NotificationLoop.withoutServedPings(List.of(draftOf("а"), pingOf(), draftOf("б"), pingOf())),
                "две пары подряд");
        assertEquals(List.of(),
                NotificationLoop.withoutServedPings(List.of(draftOf("а"), pingOf(), pingOf())),
                "черновик и два пинка подряд");
        assertEquals(List.of(),
                NotificationLoop.withoutServedPings(List.of(draftOf("1"), pingOf(), draftOf("2"), pingOf(),
                        draftOf("3"), pingOf())),
                "три пары подряд");
    }

    /** Пинк нулевым сообщением — единственный случай, где черновику брать неоткуда. */
    @Test
    void aLonePingAtTheStartOfHistoryIsRemovedWithoutWalkingOffTheList() {
        assertEquals(List.of(), NotificationLoop.withoutServedPings(List.of(pingOf())),
                "без стража «i > 0» проверка черновика идёт по индексу -1");
        assertEquals(List.of(Message.user("реплика человека")),
                NotificationLoop.withoutServedPings(List.of(pingOf(), Message.user("реплика человека"))),
                "и сосед справа от пинка не трогается");
    }

    /** Зачистка трогает только пары: одинокий черновик и исполненный шаг целы. */
    @Test
    void anUnpairedDraftAndAServedStepAreNotTouched() {
        Message screen = Message.user("снимок чата");
        Message lone = draftOf("а");
        assertEquals(List.of(screen, lone), NotificationLoop.withoutServedPings(List.of(screen, lone)),
                "черновик без пинка — её текст, а не мусор");

        Message served = servedStep();
        assertEquals(List.of(screen, served),
                NotificationLoop.withoutServedPings(List.of(screen, served, pingOf())),
                "перед пинком стоит исполненный шаг с вызовами — убирать его нельзя");
        assertEquals(List.of(served), NotificationLoop.withoutServedPings(List.of(served, pingOf())),
                "пинк без черновика уходит один");
    }

    @Test
    void theMissedStepHandsItsIntentionToTheNextStep() {
        // 23:57:55: на шаге 0 модель задумала реакцию, шаг 1 под required поставил
        // wait — своего черновика она уже не видела
        String draft = "- thought: надо поддержать.\n- intention: поставить реакцию на его арт.";
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(plainText(draft));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("тебе написали"));

        assertEquals(2, llm.calls);
        List<Message> second = llm.seenContexts.get(1);
        assertTrue(second.stream().anyMatch(m -> m.role() == Message.Role.ASSISTANT
                        && String.valueOf(m.content()).contains("- intention: поставить реакцию")),
                "шаг 1 должен видеть намерение шага 0: " + second);
        assertTrue(llm.seenContexts.get(0).stream().noneMatch(m -> m.role() == Message.Role.ASSISTANT),
                "до промаха черновика в истории не было");
    }

    /** Снимок внутри хода добавляет новую полку, не переписывая отправленный префикс. */
    @Test
    void aSnapshotInsideTheTurnKeepsMessagePositions() {
        String ping = NotificationLoop.serviceInsertions().getFirst();
        Toolbox choice = new Toolbox(
                Tool.simple("open", "Открывает чат", arguments -> """
                        You switched to the chat "papik" in Telegram.
                        <message message_id="9">привет, свежая</message>
                        <instructions>
                        You are in private chat with papik. Answer as yourself.
                        </instructions>
                        <favourite_stickers>
                          - sticker_id="1" emoji="❤️": Chibi anime character with white hair.
                        </favourite_stickers>"""),
                // вторая тулза не даёт циклу открыть чат молча на входе хода
                Tool.simple("ignore", "Игнорирует", arguments -> "ok"));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(plainText("- thought: надо ответить.\n- intention: послать привет."));
        llm.willRespond(finishing());                                   // ход 1, шаг 1
        llm.willRespond(withToolCalls(List.of(call("open")), 10));      // ход 2, шаг 0
        llm.willRespond(finishing());                                   // ход 2, шаг 1
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("первый ход", screenWithShelf("прежняя")));
        List<Message> before = loop.context();
        loop.process(new Notification("второй ход", choice));

        List<Message> after = loop.context();
        assertEquals(before, after.subList(0, before.size()), "прежний префикс не переписан");
        assertEquals(before, llm.seenContexts.get(2).subList(0, before.size()),
                "и модель на старте хода видит тот же префикс");
        assertEquals(1, withText(after, ping.substring(0, 40)),
                "пинг прошлого хода остался на своём месте: " + after);
        assertEquals(2, withText(after, "</favourite_stickers>"), after.toString());
        assertEquals(2, withText(after, "</instructions>"), after.toString());
        assertTrue(after.stream().anyMatch(m -> String.valueOf(m.content()).contains("свежая")),
                "изменившаяся полка сохранена: " + after);
    }

    /** Снимок без полки не должен переписывать прежнюю историю. */
    @Test
    void notesWithoutShelfDoNotRewriteTheHistory() {
        Toolbox screen = new Toolbox(Tool.simple("open", "Открывает чат", arguments -> """
                You switched to the chat "papik" in Telegram.
                <message message_id="1">привет, прежняя</message>
                <instructions>
                You are in private chat with papik. Answer as yourself.
                </instructions>"""));
        Toolbox fresh = new Toolbox(Tool.simple("open", "Открывает чат", arguments -> """
                You switched to the chat "papik" in Telegram.
                <message message_id="2">привет, свежая</message>
                <instructions>
                You are in private chat with papik. Answer as yourself.
                </instructions>"""));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        RotatingMemory memory = new RotatingMemory();
        loop.memory(memory);

        loop.process(new Notification("первый ход", screen));
        List<Message> before = loop.context();
        loop.process(new Notification("второй ход", fresh));

        List<Message> after = loop.context();
        assertEquals(before, after.subList(0, before.size()), "старший префикс остаётся нетронутым");
        assertEquals(2, withText(after, "</instructions>"), after.toString());
        assertEquals(2, withText(after, "</your_diary_page>"), after.toString());
    }

    @Test
    void theSystemPromptStaysStableAndTheSurroundingsRideTheUserMessage() {
        // системный промпт — префикс запроса: меняющееся окружение в нём ломало
        // бы кэш посредника на каждом шаге
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.surroundings(() -> "<around_you>\nСейчас вечер, 21:40.\n</around_you>\n");

        loop.process(new Notification("тебе написали"));

        assertFalse(llm.seenPrompts.getFirst().contains("around_you"),
                "окружения в системном промпте нет: " + llm.seenPrompts.getFirst());
        String first = llm.seenContexts.getFirst().getFirst().content();
        assertTrue(first.contains("Current time:"), first);
        assertTrue(first.endsWith("<around_you>\nСейчас вечер, 21:40.\n</around_you>"), first);
        assertFalse(first.contains("\n\n<around_you>"), "без лишней пустой строки: " + first);
    }

    @Test
    void aMidTurnScreenshotDoesNotEraseTheCurrentSurroundings() {
        // открытие чата посреди хода приносит свежую полку, но не окружение:
        // снимать его из текущего сообщения нельзя, иначе префикс хода поедет
        Toolbox tools = new Toolbox(
                Tool.simple("open", "Открывает чат", arguments -> """
                        You switched to the chat "papik" in Telegram.
                        <message message_id="9">привет, свежая</message>
                        <favourite_stickers>
                          - sticker_id="1" emoji="❤️": Chibi anime character with white hair.
                        </favourite_stickers>"""),
                Tool.simple("ignore", "Игнорирует", arguments -> "ok"));

        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("open")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, tools);
        loop.surroundings(() -> "<around_you>\nСейчас вечер, 21:40.\n</around_you>\n");

        loop.process(new Notification("тебе написали"));

        assertEquals(1, withText(loop.context(), "<around_you>"),
                "окружение текущего хода осталось одно: " + loop.context());
        assertTrue(loop.context().getFirst().content().contains("<around_you>"),
                "и именно в сообщении хода: " + loop.context().getFirst().content());
        assertEquals(1, withText(loop.context(), "</favourite_stickers>"),
                "свежая полка осталась одна: " + loop.context());
    }

    @Test
    void aNewTurnKeepsTheOldPrefixAndAddsFreshSurroundings() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.surroundings(() -> "<around_you>\nСейчас вечер, 21:40.\n</around_you>\n");

        loop.process(new Notification("первый ход", screenWithShelf("прежняя")));
        List<Message> before = loop.context();
        loop.process(new Notification("второй ход"));

        List<Message> after = loop.context();
        assertEquals(before, after.subList(0, before.size()), "префикс с прежним окружением не тронут");
        assertEquals(2, withText(after, "<around_you>"), after.toString());
        List<String> users = after.stream()
                .filter(message -> message.role() == Message.Role.USER)
                .map(Message::content)
                .toList();
        assertTrue(users.getFirst().contains("<around_you>"),
                "прежнее окружение остаётся: " + users.getFirst());
        assertTrue(users.getLast().contains("<around_you>"),
                "новое окружение на месте: " + users.getLast());
    }

    @Test
    void sleepyNoteRidesOnlyTheWokenOwnerIncomingTurnWithoutRewritingPrefix() {
        long ownerId = 42L;
        String note = "[сейчас ночь, тебя разбудил создатель — ты только что спала]";
        AtomicBoolean woken = new AtomicBoolean(true);
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.surroundings(notification -> {
            String base = "<around_you>\nСейчас ночь, 03:10.\n</around_you>";
            if (notification.trigger() == Notification.Trigger.INCOMING
                    && notification.personId() == ownerId
                    && woken.getAndSet(false)) {
                return base + "\n" + note;
            }
            return base;
        });

        loop.process(new Notification("чужое сообщение").about(99L));
        List<Message> afterStranger = loop.context();
        loop.process(new Notification("порыв владельцу").about(ownerId).onOwnInitiative());
        List<Message> afterImpulse = loop.context();
        loop.process(new Notification("сообщение владельца").about(ownerId));
        List<Message> afterOwner = loop.context();
        loop.process(new Notification("второе сообщение владельца").about(ownerId));
        List<Message> afterFollowUp = loop.context();

        assertEquals(afterStranger, afterImpulse.subList(0, afterStranger.size()));
        assertEquals(afterImpulse, afterOwner.subList(0, afterImpulse.size()));
        assertEquals(afterOwner, afterFollowUp.subList(0, afterOwner.size()), "ранний префикс не переписывается");

        List<String> users = afterFollowUp.stream()
                .filter(message -> message.role() == Message.Role.USER)
                .map(Message::content)
                .toList();
        assertFalse(llm.seenContexts.get(1).getLast().content().contains(note),
                "порыв не получает сонную пометку: " + llm.seenContexts.get(1).getLast().content());
        assertFalse(users.get(0).contains(note), "чужой ход не получает сонную пометку");
        assertTrue(users.get(1).endsWith(note), "ход владельца получает пометку в хвосте: " + users.get(1));
        assertFalse(users.get(2).contains(note), "повторный ход владельца пометку не получает");
    }

    @Test
    void serviceNotesAreKnownToTheReteller() {
        // пересказ вырезает приписки цикла по списку: чего в списке нет —
        // однажды уедет в дневник как слова разговора
        List<String> notes = NotificationLoop.serviceInsertions();

        assertTrue(notes.stream().anyMatch(note -> note.contains("What's your next action?")),
                "подсказка про следующий шаг приписана к чужому тексту: " + notes);
        assertTrue(notes.stream().anyMatch(note -> note.contains("Earlier successful actions")),
                "записка о недосказанных действиях тоже: " + notes);
    }

    @Test
    void serviceNotesStayOutOfDerivedHistory() {
        Message screen = Message.user("снимок чата");
        Message next = Message.toolResult("c1",
                "Success\n" + NotificationLoop.NEXT_ACTION_PREFIX + "send_telegram_message, wait");
        Message partial = Message.toolResult("c2",
                "ok\n" + NotificationLoop.PARTIAL_NOTE_PREFIX + "не повторять\nвторая строка");
        Message onlyTail = Message.toolResult("c3",
                NotificationLoop.NEXT_ACTION_PREFIX + "wait");
        Message snapshot = Message.toolResult("c4",
                "chat1\n" + NotificationLoop.NEXT_ACTION_PREFIX + "quoted\nchat2");
        Message human = Message.user(NotificationLoop.NEXT_ACTION_PREFIX + "не трогать");

        List<Message> clean = NotificationLoop.withoutServedPings(
                List.of(screen, next, partial, onlyTail, snapshot, human));

        assertEquals(List.of(
                screen,
                Message.toolResult("c1", "Success"),
                Message.toolResult("c2", "ok"),
                Message.toolResult("c3", ""),
                snapshot,
                human), clean, "хвостовые подсказки срезаны, снимок и реплика человека целы");
    }

    @Test
    void theNextStepHintOnlyNamesActions() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("ask")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm,
                new Toolbox(Tool.simple("ask", "Спрашивает память", arguments -> "вспомнила")));

        loop.process(new Notification("тебе написали"));

        String hint = loop.context().stream()
                .map(Message::content)
                .filter(java.util.Objects::nonNull)
                .filter(text -> text.contains("What's your next action?"))
                .findFirst().orElse("");
        assertTrue(hint.contains("The following tools available"), "подсказка должна быть на месте: " + hint);
        assertFalse(hint.contains("Use #ask"),
                "вспоминание решает код, а не напоминание в каждом шаге: " + hint);
    }
}
