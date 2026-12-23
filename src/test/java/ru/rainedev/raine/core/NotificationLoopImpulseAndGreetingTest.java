package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.rainedev.raine.core.LoopTestHarness.call;
import static ru.rainedev.raine.core.LoopTestHarness.finishing;
import static ru.rainedev.raine.core.LoopTestHarness.loopWith;
import static ru.rainedev.raine.core.LoopTestHarness.mutating;
import static ru.rainedev.raine.core.LoopTestHarness.opening;
import static ru.rainedev.raine.core.LoopTestHarness.plainText;
import static ru.rainedev.raine.core.LoopTestHarness.screenWithShelf;
import static ru.rainedev.raine.core.LoopTestHarness.seenText;
import static ru.rainedev.raine.core.LoopTestHarness.withToolCalls;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.core.LoopTestHarness.ScriptedLlm;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.memory.Origin;
import ru.rainedev.raine.memory.Source;

class NotificationLoopImpulseAndGreetingTest {

    @Test
    void anIdleImpulseRollsBackOntoUntouchedHistory() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("тебе написали", screenWithShelf("прежняя")));
        loop.windBackLastTalk(Duration.ofMinutes(31));
        List<Message> before = loop.context();

        loop.process(new Notification("порыв, который ни к чему не привёл", screenWithShelf("свежая"))
                .onOwnInitiative());

        assertEquals(before, loop.context(), "холостой порыв возвращает префикс целиком, вместе с полкой");
    }

    /** Откат холостого порыва возвращает снимок истории целиком, вместе с парой. */
    @Test
    void anIdleImpulseRollsBackOntoHistoryWithTheServedPair() {
        String draft = "- thought: надо ответить.\n- intention: послать привет.";
        String ping = NotificationLoop.serviceInsertions().getFirst();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(plainText(draft));    // ход 1, шаг 0 — промах
        llm.willRespond(finishing());         // ход 1, шаг 1
        llm.willRespond(finishing());         // порыв, шаг 0 — холостой
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("первый ход", screenWithShelf("прежняя")));
        List<Message> before = loop.context();
        assertTrue(before.stream().anyMatch(m -> String.valueOf(m.content()).startsWith(ping)),
                "пара пережила конец хода: " + before);

        loop.windBackLastTalk(Duration.ofMinutes(31));
        loop.process(new Notification("порыв, который ни к чему не привёл", screenWithShelf("свежая"))
                .onOwnInitiative());

        List<Message> after = loop.context();
        assertEquals(before, after, "откат возвращает историю целиком, вместе с парой и полкой");
        assertTrue(after.stream().noneMatch(m -> String.valueOf(m.content()).contains("свежая")),
                "порыв откатился, его снимка нет: " + after);
    }

    @Test
    void anImpulseActsInOneStepLikeSilence() {
        // чат открыт на шаге 0, поэтому отправка — первый и единственный шаг:
        // бездействие не должно быть дешевле действия
        List<String> acted = new ArrayList<>();
        Toolbox available = new Toolbox(opening(mutating("send_telegram_message", acted)));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("порыв", available, true, 777, 777).onOwnInitiative());

        assertEquals(1, llm.calls, "действие не должно стоить дороже молчания");
        assertEquals(List.of("send_telegram_message"), acted);
        assertTrue(seenText(llm).contains("CHAT OPENED"), "история открытого чата видна сразу");
    }

    @Test
    void anImpulseStillCostsOneStepForSilence() {
        List<String> acted = new ArrayList<>();
        Toolbox available = new Toolbox(opening(mutating("send_telegram_message", acted)));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.process(new Notification("порыв", available, true, 777, 777).onOwnInitiative());

        assertEquals(1, llm.calls);
        assertTrue(acted.isEmpty());
    }

    @Test
    void quietNightIsSleepable() {
        NotificationLoop loop = loopWith(new ScriptedLlm(), new Toolbox());

        assertFalse(loop.talkAlive(), "тишина: спать можно");
    }

    @Test
    void unreadQueueKeepsHerAwake() {
        NotificationLoop loop = loopWith(new ScriptedLlm(), new Toolbox());

        loop.submit(new Notification("тебе написали"));

        assertTrue(loop.talkAlive(), "в очереди непрочитанное — спать нельзя");
    }

    @Test
    void justFinishedTalkStillCountsAsLively() {
        // спать не пускает именно настоящая переписка: ответила полчаса назад —
        // человек ещё здесь и может ответить
        List<String> acted = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox(mutating("send_telegram_message", acted)));

        loop.process(new Notification("тебе написали"));

        assertTrue(loop.talkAlive(), "отвеченное сообщение — живой разговор");
    }

    @Test
    void aSilentTurnDoesNotHoldHerUp() {
        // фоновый шум сон не откладывает: прочитала пост в канале и промолчала —
        // это не разговор, а перед сном такое молчание случается каждые полчаса
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("пост из канала"));

        assertFalse(loop.talkAlive(), "молчаливый ход не живой разговор — ложиться можно");
    }

    @Test
    void herOwnGoodbyeDoesNotPutOffSleep() {
        // прощание на ночь — её же ход, никто его не ждёт: он не должен отмерять
        // поблажку, из-за которой она ложится на десять минут позже слова «споки»
        List<String> acted = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox(mutating("send_telegram_message", acted)));

        loop.process(new Notification("пора сказать спокойной ночи").asGreeting());

        assertFalse(loop.talkAlive(), "собственное прощание сон не откладывает");
        assertEquals(1, acted.size(), "прощание всё-таки отправлено");
    }

    @Test
    void anAnswerToHimStillKeepsHerUp() {
        // а вот ответ на его слова — живой разговор: уходить спать посреди него нельзя
        List<String> acted = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox(mutating("send_telegram_message", acted)));

        loop.process(new Notification("он ответил на её прощание"));

        assertTrue(loop.talkAlive(), "ответ на чужое сообщение — разговор");
    }

    @Test
    void silentTurnLeavesTheConversationClockWhereItWas() {
        // ход без видимого действия — это её решение промолчать, а не разговор:
        // холостые порывы каждые полчаса сдвигали «последний разговор был только
        // что», и следующий приходил поверх тишины, которую она сама устроила.
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());

        loop.process(new Notification("тебе написали"));

        assertEquals("", loop.lastTalkStatus(), "молчание не было последним разговором");
        assertFalse(loop.talkAlive(), "и сон оно не откладывает");
    }

    @Test
    void theMarksOfAnIdleImpulseAreReleasedEvenIfHistoryWasRebuilt() {
        // пересказ посреди хода обнуляет историю — и прежний код на этом
        // останавливался, leaving отметки «это уже вспоминалось» и «это уже было
        // в снимке» потраченными до конца дня
        boolean[] undone = {false};
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("wait")), 50_000));
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.idleImpulseSnapshot(() -> () -> undone[0] = true);
        loop.onContextOverflow(loop::clearContext);

        loop.process(new Notification("порыв в никуда").onOwnInitiative());

        assertTrue(undone[0], "отметки снимаются независимо от того, успели ли пересобрать историю");
    }

    @Test
    void impulseIsSkippedWhileTheConversationIsStillFresh() {
        List<String> acted = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox(mutating("send_telegram_message", acted)));
        loop.process(new Notification("тебе написали"));
        int calls = llm.calls;

        loop.process(new Notification("порыв написать первой").onOwnInitiative());

        assertEquals(2, calls, "обычный ход: ответ и завершение");
        assertEquals(calls, llm.calls, "порыв поверх только что отвеченного сообщения модели не показывается");
    }

    @Test
    void impulseIsAllowedOnceTheConversationHasGoneQuiet() {
        List<String> acted = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox(mutating("send_telegram_message", acted)));
        loop.process(new Notification("тебе написали"));
        loop.windBackLastTalk(java.time.Duration.ofMinutes(31));

        loop.process(new Notification("порыв написать первой").onOwnInitiative());

        assertEquals(3, llm.calls, "полчаса тишины — порыв законен");
    }

    @Test
    void idleImpulseLeavesNoTraceInTheContext() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.chatOrigin(id -> new Origin(id, Source.OWNER_DM));
        loop.process(new Notification("тебе написали").from(777));
        loop.windBackLastTalk(java.time.Duration.ofMinutes(31));
        List<Message> before = loop.context();
        Origin beforeOrigin = loop.contextOrigin();
        assertTrue(before.size() > 1, "разговор в контексте есть: " + before);

        loop.process(new Notification("порыв, который ни к чему не привёл").onOwnInitiative().from(1));

        assertEquals(before, loop.context(), "холостой порыв не оставляет следа в истории");
        assertEquals(beforeOrigin, loop.contextOrigin(), "и в метке разговора");
    }

    @Test
    void idleImpulseRollsBackWhatLivesOutsideTheContext() {
        boolean[] undone = {false};
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.idleImpulseSnapshot(() -> () -> undone[0] = true);

        loop.process(new Notification("порыв в никуда").onOwnInitiative());

        assertTrue(undone[0], "воспоминания и показанные снимки потрачены зря — их тоже надо вернуть");
    }

    @Test
    void impulseThatActuallyWroteKeepsItsTrace() {
        List<String> acted = new ArrayList<>();
        boolean[] undone = {false};
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());
        NotificationLoop loop = loopWith(llm, new Toolbox(mutating("send_telegram_message", acted)));
        loop.idleImpulseSnapshot(() -> () -> undone[0] = true);
        List<Message> before = loop.context();

        loop.process(new Notification("порыв, из которого вышла реплика").onOwnInitiative());

        assertFalse(undone[0], "состояние состоявшегося разговора откатывать нельзя");
        assertTrue(loop.context().size() > before.size(), "сказанное остаётся в истории");
        assertTrue(loop.lastTalkStatus().contains("send_telegram_message"), loop.lastTalkStatus());
    }

    @Test
    void greetingFinishesOnReplyDeliveryAndNotifiesCallback() {
        List<Long> deliveredTo = new ArrayList<>();
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .buildOutcome(arguments -> Tool.Outcome.delivered("Sent."));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox(send));
        loop.onGreetingDelivered(n -> deliveredTo.add(n.personId()));
        loop.process(new Notification("пожелай спокойной ночи", new Toolbox(), true).about(42).asGreeting());

        assertEquals(1, llm.seenContexts.size(), "GREETING завершается на 1-м шаге после доставки реплики");
        assertEquals(List.of(42L), deliveredTo, "коллбэк доставки приветствия вызван");
    }

    @Test
    void greetingWaitFinishesWithoutDeliveryCallback() {
        List<Long> deliveredTo = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox());
        loop.onGreetingDelivered(n -> deliveredTo.add(n.personId()));
        loop.process(new Notification("пожелай спокойной ночи", new Toolbox(), true).about(42).asGreeting());

        assertTrue(deliveredTo.isEmpty(), "молчание (#wait) не считается доставкой приветствия");
    }

    @Test
    void greetingDoesNotFinishOnMutatingToolWithoutDeliversReply() {
        List<Long> deliveredTo = new ArrayList<>();
        Tool photo = Tool.named("take_photo")
                .describedAs("Снимок")
                .mutating()
                .build(arguments -> "photo.jpg");
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .buildOutcome(arguments -> Tool.Outcome.delivered("Sent."));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("take_photo")), 10));
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox(photo, send));
        loop.onGreetingDelivered(n -> deliveredTo.add(n.personId()));
        loop.process(new Notification("пожелай спокойной ночи", new Toolbox(), true).about(42).asGreeting());

        assertEquals(2, llm.seenContexts.size(), "mutating без deliversReply не завершает GREETING");
        assertEquals(List.of(42L), deliveredTo, "доставка отмечена после send_telegram_message");
    }

    @Test
    void greetingPartialFailureAfterDeliveredReplyFinishesTurn() {
        List<Long> deliveredTo = new ArrayList<>();
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .buildOutcome(arguments -> Tool.Outcome.delivered("Sent."));
        Tool bad = Tool.simple("bad", "Ломается", arguments -> {
            throw new LowQualityException("слишком длинно");
        });
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message"), call("bad")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox(send, bad));
        loop.onGreetingDelivered(n -> deliveredTo.add(n.personId()));
        loop.process(new Notification("пожелай спокойной ночи", new Toolbox(), true).about(42).asGreeting());

        assertEquals(1, llm.seenContexts.size(), "при частичном отказе после доставки GREETING завершается сразу");
        assertEquals(List.of(42L), deliveredTo);
    }

    @Test
    void greetingTextRefusalDoesNotFinishOrMarkDeliveredUntilActualDelivery() {
        List<Long> deliveredTo = new ArrayList<>();
        int[] attempts = {0};
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .buildOutcome(arguments -> attempts[0]++ == 0
                        ? Tool.Outcome.text("The message could not be sent.")
                        : Tool.Outcome.delivered("Sent."));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());

        NotificationLoop refusedLoop = loopWith(llm, new Toolbox(send));
        refusedLoop.onGreetingDelivered(n -> deliveredTo.add(n.personId()));
        refusedLoop.process(new Notification("пожелай спокойной ночи", new Toolbox(), true).about(42).asGreeting());

        assertEquals(2, llm.seenContexts.size(), "текстовый отказ не завершает GREETING");
        assertEquals("", refusedLoop.lastTalkStatus(), "текстовый отказ не выставляет lastAction");
        assertTrue(deliveredTo.isEmpty(), "текстовый отказ не вызывает onGreetingDelivered");

        attempts[0] = 0;
        ScriptedLlm retryLlm = new ScriptedLlm();
        retryLlm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        retryLlm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        retryLlm.willRespond(finishing());

        NotificationLoop deliveredLoop = loopWith(retryLlm, new Toolbox(send));
        deliveredLoop.onGreetingDelivered(n -> deliveredTo.add(n.personId()));
        deliveredLoop.process(new Notification("пожелай спокойной ночи", new Toolbox(), true).about(42).asGreeting());

        assertEquals(2, retryLlm.seenContexts.size(), "GREETING завершается только после фактической доставки");
        assertEquals(List.of(42L), deliveredTo);
    }

    @Test
    void impulseTextRefusalThenWaitRollsBackAsIdle() {
        boolean[] undone = {false};
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .buildOutcome(arguments -> Tool.Outcome.text("Too many messages in a row."));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox(send));
        loop.idleImpulseSnapshot(() -> () -> undone[0] = true);
        loop.process(new Notification("напиши сама", new Toolbox(), true).onOwnInitiative());

        assertEquals(2, llm.seenContexts.size(), "текстовый отказ не завершает IMPULSE");
        assertTrue(loop.context().isEmpty(), "холостой порыв после текстового отказа и wait откатывается");
        assertEquals("", loop.lastTalkStatus(), "холостой порыв не выставляет lastAction");
        assertTrue(undone[0], "внешние отметки порыва сняты");
    }

    @Test
    void impulsePartialFailureAfterActedFinishesAndKeepsHistoryWithoutPartialNote() {
        Tool react = Tool.named("react_with_emoji")
                .describedAs("Реакция")
                .mutating()
                .buildOutcome(arguments -> Tool.Outcome.acted("Reacted."));
        Tool bad = Tool.simple("bad", "Ломается", arguments -> {
            throw new LowQualityException("слишком длинно");
        });
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("react_with_emoji"), call("bad")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox(react, bad));
        loop.process(new Notification("напиши сама", new Toolbox(), true).onOwnInitiative());

        assertEquals(1, llm.seenContexts.size(), "IMPULSE после PartialFailure с acted завершается сразу");
        assertTrue(loop.lastTalkStatus().contains("react_with_emoji"), loop.lastTalkStatus());
        assertFalse(loop.context().isEmpty(), "история порыва с видимым действием не откатывается");
        Message lastTool = loop.context().getLast();
        assertEquals(Message.Role.TOOL, lastTool.role());
        assertFalse(lastTool.content().contains(NotificationLoop.PARTIAL_NOTE_PREFIX), lastTool.content());
    }

    @Test
    void greetingPartialFailureUpdatesLastActionSkipsImpulseAndOmitsPartialNote() {
        List<Long> deliveredTo = new ArrayList<>();
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .buildOutcome(arguments -> Tool.Outcome.delivered("Sent."));
        Tool bad = Tool.simple("bad", "Ломается", arguments -> {
            throw new LowQualityException("слишком длинно");
        });
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message"), call("bad")), 10));
        llm.willRespond(finishing());

        NotificationLoop loop = loopWith(llm, new Toolbox(send, bad));
        loop.onGreetingDelivered(n -> deliveredTo.add(n.personId()));
        loop.process(new Notification("доброе утро", new Toolbox(), true).about(42).asGreeting());

        assertEquals(1, llm.seenContexts.size());
        assertEquals(List.of(42L), deliveredTo);
        assertTrue(loop.lastTalkStatus().contains("send_telegram_message"), loop.lastTalkStatus());
        Message lastTool = loop.context().getLast();
        assertEquals(Message.Role.TOOL, lastTool.role());
        assertFalse(lastTool.content().contains(NotificationLoop.PARTIAL_NOTE_PREFIX), lastTool.content());

        loop.process(new Notification("порыв следом", new Toolbox(), true).onOwnInitiative());
        assertEquals(1, llm.seenContexts.size(), "следующий IMPULSE пропускается как talkedRecently()");
    }

    @Test
    void greetingKindSurvivesAboutAndFromResetsOnOtherTriggersAndDoesNotCollide() {
        Notification night = new Notification("спокойной ночи", new Toolbox(), true)
                .asGreeting(Goodnights.Kind.NIGHT)
                .about(42)
                .from(42);
        assertEquals(Goodnights.Kind.NIGHT, night.greetingKind());
        assertNull(night.onOwnInitiative().greetingKind());
        assertNull(night.fromCode().greetingKind());

        Notification nonGreeting = new Notification("обычное", new Toolbox(), false, 42, 42,
                Notification.Trigger.INCOMING, Goodnights.Kind.MORNING);
        assertNull(nonGreeting.greetingKind(), "не-GREETING уведомление сбрасывает greetingKind в null");

        Notification morning = new Notification("доброе утро", new Toolbox(), true)
                .about(42)
                .from(42)
                .asGreeting(Goodnights.Kind.MORNING);

        List<Goodnights.Kind> deliveredKinds = new ArrayList<>();
        Tool send = Tool.named("send_telegram_message")
                .describedAs("Отправляет")
                .mutating()
                .buildOutcome(arguments -> Tool.Outcome.delivered("Sent."));
        ScriptedLlm llm = new ScriptedLlm();
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));
        llm.willRespond(withToolCalls(List.of(call("send_telegram_message")), 10));

        NotificationLoop loop = loopWith(llm, new Toolbox(send));
        loop.onGreetingDelivered(n -> deliveredKinds.add(n.greetingKind()));
        loop.process(night);
        loop.process(morning);

        assertEquals(List.of(Goodnights.Kind.NIGHT, Goodnights.Kind.MORNING), deliveredKinds,
                "два приветствия для одного personId не перезатирают вид друг друга");
    }
}
