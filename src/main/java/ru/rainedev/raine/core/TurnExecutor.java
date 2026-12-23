package ru.rainedev.raine.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;
import ru.rainedev.raine.memory.Audience;
import ru.rainedev.raine.memory.Memory;
import ru.rainedev.raine.memory.Origin;
import ru.rainedev.raine.memory.Source;

final class TurnExecutor {

    private static final Logger log = LoggerFactory.getLogger(TurnExecutor.class);

    /** Страховка от зацикливания: живой ход столько шагов не занимает. */
    private static final int MAX_STEPS_PER_NOTIFICATION = 24;

    /**
     * Сколько шагов подряд модель может не звать ни одного инструмента. Живой
     * ответ спотыкается один-два раза, третий подряд означает, что она упёрлась,
     * и каждый следующий шаг — это полный контекст за деньги.
     */
    private static final int MAX_EMPTY_STEPS = 3;

    /** Как долго после настоящего ответа разговор считается ещё живым. */
    static final Duration TALK_GRACE = Duration.ofMinutes(10);

    /** Сколько должно пройти после настоящего ответа, чтобы порыв был уместен. */
    private static final Duration IMPULSE_QUIET = Duration.ofMinutes(Spontaneity.MIN_MINUTES);

    /**
     * Сколько ждать перед единственным повтором после отказа контент-фильтра.
     * Секунда: вердикт входной безопасности приходит сразу, ждать дольше
     * ничего «остудить» не может — очередь стоит, а человек остаётся без ответа.
     */
    private Duration filterRetryPause = Duration.ofSeconds(1);

    /** Когда закончился последний ход, в котором она что-то сделала. */
    private volatile Instant lastTalk = Instant.EPOCH;

    /** Когда она отвечала тому, кто написал ей: без её собственных слов. */
    private volatile Instant lastAnswer = Instant.EPOCH;

    /** Чем закончился последний ход, в котором она что-то сделала. */
    private volatile String lastTalkAction = "";

    private final Object contextLock = new Object();
    private final List<Message> context = new ArrayList<>();
    private long contextResetVersion;
    private volatile Turn active;

    /** Вызывается при завершении GREETING-хода, в котором реплика реально доставлена. */
    private volatile Consumer<Notification> onGreetingDelivered = n -> { };

    private final LlmClient llm;
    private final Supplier<String> systemPrompt;
    private final Toolbox alwaysAvailable;
    private final long contextTokenLimit;
    private final BooleanSupplier stopping;
    private final Consumer<Duration> pause;

    /** Что делать с распухшим контекстом. Позже здесь появится запись в дневник. */
    private Runnable onContextOverflow = () -> {};

    /** Что сделать, когда контекст выброшен: вместе с ним забываются снимки чатов. */
    private Runnable onContextCleared = () -> {};

    /** Откат того, что живёт вне контекста, если порыв кончился молчанием. */
    private Supplier<Runnable> outsideContext = () -> () -> {};

    private Memory memory = Memory.NONE;

    /**
     * Что дописать к системному промпту, когда известно, кому она отвечает.
     * Доверие к человеку меняет тон — это и есть дописка. Пусто по умолчанию:
     * не каждое событие про человека.
     */
    private volatile LongFunction<String> aboutPerson = id -> "";

    /**
     * Что сейчас вокруг неё: время суток и погода. Дописывается к новому
     * сообщению хода, а не к системному промпту: неизменный префикс запроса
     * должен оставаться байт в байт, иначе кэш посредника не срабатывает.
     */
    private volatile Function<Notification, String> surroundings = ignored -> "";

    /**
     * Откуда чат уведомления и насколько он закрыт. Спрашивается в тот момент,
     * когда текст чата ложится в контекст, а не когда уведомление создано: событие
     * из очереди иначе приписало бы свой чат чужому разговору, который ещё не
     * сохранён.
     */
    private volatile LongFunction<Origin> chatOrigin = id -> Origin.GENERAL;

    /**
     * Доверие к тому, кому она отвечает: по нему память решает, что показывать.
     * Нет человека в файле доверия — ноль, как и в разговоре.
     */
    private volatile LongFunction<Integer> trustOf = id -> 0;

    /**
     * Откуда родом то, что уже легло в контекст: строжайшая метка затронутых
     * чатов и чат, который её задал. Разговор задевает несколько чатов, а запись
     * в дневник уходит из него одна. Пишет поток ядра, читает и тот, кто
     * останавливает бота, — поэтому одна пара на атомарную замену.
     */
    private final AtomicReference<Origin> contextOrigin = new AtomicReference<>(Origin.GENERAL);

    /**
     * Кому память показывает записи прямо сейчас. Во время хода читается и из
     * подагента поиска, поэтому volatile.
     */
    private volatile Audience audience = Audience.STRANGER;

    static final class Turn {
        private final Notification notification;
        private final long startedAt = System.currentTimeMillis();
        private final long contextResetVersion;
        private long tokens;
        private int step;
        private boolean recall = true;
        private boolean prepared;
        /** До первого текстового промаха шаги свободные, дальше до конца хода — только вызовы. */
        private boolean forceToolCall;
        /** Сколько шагов подряд модель не позвала ни одного инструмента. */
        private int emptySteps;
        /** Повтор после отказа контент-фильтра сделан ровно один раз за ход. */
        private boolean filterRetried;
        /** Повтор после отказа антиповтора разрешён ровно один раз за ход. */
        private boolean repeatRetried;
        /** Была ли в этом ходе фактически доставлена реплика человеку. */
        private boolean replyDelivered;
        /** Что вклеила память в этом ходе — чтобы снять, если ход провалился. */
        private RecallSnapshot recallSnapshot;
        /** Последнее действие, видимое человеку: send_telegram_message, react_with_emoji. */
        private String lastAction = "";
        /** Чем был контекст до хода порыва: холостый ход не должен оставлять следа. */
        private List<Message> contextBefore;
        private Origin originBefore;
        private Runnable undoOutside;

        private Turn(Notification notification, long contextResetVersion) {
            this.notification = notification;
            this.contextResetVersion = contextResetVersion;
        }
    }

    /**
     * Снимок вклейки: куда она легла, чем было сообщение до неё и что память
     * уже считала вспомненным. Нужен, чтобы ход, зарубленный фильтром на
     * пустом месте, не оставлял в истории страницы дневника, которых модель
     * так и не увидела в ответе.
     */
    private record RecallSnapshot(int index, Message original, Set<Long> injectedBefore) {}

    TurnExecutor(LlmClient llm, Supplier<String> systemPrompt, Toolbox alwaysAvailable,
                 long contextTokenLimit, BooleanSupplier stopping, Consumer<Duration> pause) {
        this.llm = llm;
        this.systemPrompt = systemPrompt;
        this.alwaysAvailable = alwaysAvailable;
        this.contextTokenLimit = contextTokenLimit;
        this.stopping = stopping;
        this.pause = pause;
    }

    void onGreetingDelivered(Consumer<Notification> listener) {
        this.onGreetingDelivered = listener == null ? n -> { } : listener;
    }

    void onContextOverflow(Runnable action) {
        this.onContextOverflow = action;
    }

    void onContextCleared(Runnable action) {
        this.onContextCleared = action;
    }

    void memory(Memory memory) {
        this.memory = memory;
    }

    void aboutPerson(LongFunction<String> suffix) {
        this.aboutPerson = suffix;
    }

    void surroundings(Supplier<String> suffix) {
        surroundings(ignored -> suffix.get());
    }

    void surroundings(Function<Notification, String> suffix) {
        this.surroundings = suffix;
    }

    boolean startedBy(long personId) {
        Turn turn = active;
        return turn != null && personId != 0
                && turn.notification.trigger() == Notification.Trigger.INCOMING
                && turn.notification.personId() == personId;
    }

    void chatOrigin(LongFunction<Origin> origin) {
        this.chatOrigin = origin;
    }

    void trustOf(LongFunction<Integer> level) {
        this.trustOf = level;
    }

    void noteOrigin(Origin origin) {
        contextOrigin.accumulateAndGet(origin, Origin::strictest);
    }

    Origin contextOrigin() {
        return contextOrigin.get();
    }

    Audience audience() {
        return audience;
    }

    void idleImpulseSnapshot(Supplier<Runnable> capture) {
        this.outsideContext = capture;
    }

    void filterRetryPause(Duration pause) {
        this.filterRetryPause = pause;
    }

    void windBackLastTalk(Duration by) {
        if (!lastTalk.equals(Instant.EPOCH)) {
            lastTalk = Instant.now().minus(by);
        }
    }

    Turn active() {
        return active;
    }

    Turn takeActive() {
        Turn saved = active;
        active = null;
        return saved;
    }

    void clearActive() {
        active = null;
    }

    boolean hasActive() {
        return active != null;
    }

    void resumeIfValid(Turn turn) {
        // Чужие отложенные ходы дописывают контекст, но не сбрасывают его.
        boolean valid;
        synchronized (contextLock) {
            valid = turn != null && turn.contextResetVersion == contextResetVersion && !context.isEmpty();
        }
        if (valid) {
            active = turn;
        }
    }

    boolean answeredAgo(Duration limit) {
        Instant at = lastAnswer;
        return !at.equals(Instant.EPOCH) && Duration.between(at, Instant.now()).compareTo(limit) < 0;
    }

    boolean talkedAgo(Duration limit) {
        Instant at = lastTalk;
        return !at.equals(Instant.EPOCH) && Duration.between(at, Instant.now()).compareTo(limit) < 0;
    }

    boolean talkedRecently() {
        return talkedAgo(IMPULSE_QUIET);
    }

    List<Message> context() {
        synchronized (contextLock) {
            return List.copyOf(context);
        }
    }

    String lastTalkStatus() {
        Instant at = lastTalk;
        if (at.equals(Instant.EPOCH)) {
            return "";
        }
        String when = ago(Duration.between(at, Instant.now()));
        if (lastTalkAction.isEmpty()) {
            // молчание не было действием и напоминать о нём незачем: «в прошлый
            // раз ты промолчала» провоцирует молчать и дальше
            return "The last conversation ended %s.".formatted(when);
        }
        return "The last conversation ended %s; the last action was %s.".formatted(when, lastTalkAction);
    }

    private static String ago(Duration elapsed) {
        long minutes = elapsed.toMinutes();
        if (minutes < 1) {
            return "just now";
        }
        if (minutes < 60) {
            return minutes + (minutes == 1 ? " minute ago" : " minutes ago");
        }
        long hours = elapsed.toHours();
        if (hours < 24) {
            long rest = minutes % 60;
            return rest == 0
                    ? hours + (hours == 1 ? " hour ago" : " hours ago")
                    : hours + " h " + rest + " min ago";
        }
        long days = hours / 24;
        return days + (days == 1 ? " day ago" : " days ago");
    }

    void clearContext() {
        synchronized (contextLock) {
            context.clear();
            // разговор ушёл в дневник — следующему его метка достаться не должна
            contextResetVersion++;
        }
        contextOrigin.set(Origin.GENERAL);
        // сообщений прошлых снимков в контексте больше нет, а метка «это уже
        // читали» осталась бы — следующие снимки вышли бы пустыми
        onContextCleared.run();
    }

    /** Обработка одного уведомления целиком — до wait/pause. */
    void process(Notification notification) {
        boolean resuming = active != null && active.notification == notification;
        if (!resuming && notification.trigger() == Notification.Trigger.IMPULSE && talkedRecently()) {
            // утреннее приветствие уже написало владельцу две строки назад, а
            // порыв стоит в очереди за ним: выпускать его к модели — значит
            // платить за отказ заново всем контекстом
            log.info("Порыв пропущен: с последнего ответа {} мин",
                    Duration.between(lastTalk, Instant.now()).toMinutes());
            return;
        }
        Turn turn = beginTurn(notification, resuming);
        boolean recallMemories = turn.recall;
        for (int step = turn.step; step < MAX_STEPS_PER_NOTIFICATION; step++) {
            turn.step = step;
            if (recallMemories) {
                // память поднимается один раз за ход — на шаге 0, по входящему
                // сообщению. На шаге 1 и дальше «последние три сообщения» — это
                // уже мысли модели и ответы тулз, запрос выходит другим, и
                // каждый шаг вытаскивал новые страницы: 112 077 токенов на одну
                // реакцию — они же
                turn.recallSnapshot = recallIntoContext();
                recallMemories = false;
                turn.recall = false;
            }
            // набор пересобирается каждый шаг: инструменты появляются по ходу дела.
            // открытие чата добавляет отправку — со снимком, снятым заранее, её бы не было
            Toolbox tools = withFinishingTools(notification.tools());
            turn.prepared = true;
            String toolChoice = turn.forceToolCall ? LlmClient.TOOL_CHOICE_REQUIRED : LlmClient.TOOL_CHOICE_AUTO;
            // дописка про человека стоит рядом с промптом, а не в контексте: в
            // пересказ для дневника она попасть не должна
            ChatResponse response = llm.chat(systemPrompt.get() + aboutPerson.apply(notification.personId()),
                    context(), tools.asJson(), toolChoice);
            turn.prepared = false;
            turn.step = step + 1;
            turn.tokens += response.totalTokens();

            if (step == 0) {
                response = retryAfterPolicyFilter(turn, notification, tools, toolChoice, response);
            }
            List<ToolCall> calls = response.toolCalls();

            // мысли и намерения — то, ради чего вообще стоит смотреть в лог
            if (response.text() != null && !response.text().isBlank()) {
                log.info("Мысли: {}", response.text().strip());
            }
            if (!calls.isEmpty()) {
                log.info("Действия: {}", calls.stream().map(ToolCall::name).toList());
            }

            if (calls.isEmpty()) {
                if (handleEmptyStep(turn, response, step)) {
                    return;
                }
                continue;
            }
            turn.emptySteps = 0;

            Toolbox.StepResult stepResult;
            try {
                // инструменты открытого чата остаются до конца хода, а не до конца
                // шага: иначе на следующем шаге вернутся инструменты прежнего чата,
                // и реакция или сообщение уйдут не туда
                stepResult = tools.invokeStep(calls, appeared -> {
                    tools.add(appeared);
                    notification.tools().add(appeared);
                });
                ContextHygiene.removeSpentOpen(notification, calls, stepResult.results());
            } catch (Toolbox.PartialFailure e) {
                if (handlePartialFailure(turn, notification, response, calls, e, step)) {
                    return;
                }
                continue;
            } catch (LowQualityException e) {
                if (handleLowQuality(turn, response, e, step)) {
                    return;
                }
                continue;
            }

            synchronized (contextLock) {
                context.add(response.firstMessage().orElseThrow());
                for (Message result : stepResult.results()) {
                    ContextHygiene.appendContext(context, result);
                }
            }

            if (stepResult.replyDelivered()) {
                turn.replyDelivered = true;
            }

            if (!stepResult.visibleAction().isEmpty()) {
                turn.lastAction = stepResult.visibleAction();
            }

            if (stepFinishes(notification, calls, stepResult.visibleAction(), stepResult.replyDelivered())) {
                // действие сделано — дальше ход решает endTurn
                finishTurn(turn, step + 1, response.totalTokens() >= contextTokenLimit);
                return;
            }

            if (!tools.isEmpty()) {
                synchronized (contextLock) {
                    ContextHygiene.appendToLast(context, ContextHygiene.NEXT_ACTION_PREFIX + String.join(", ", tools.names()));
                }
            }
        }

        reportCost(turn.startedAt, turn.tokens, MAX_STEPS_PER_NOTIFICATION);
        log.warn("Достигнут предел шагов — прекращаем ход принудительно");
        endTurn(turn);
        active = null;
    }

    private Turn beginTurn(Notification notification, boolean resuming) {
        if (!resuming) {
            long resetVersion;
            List<Message> snapshotBefore = null;
            synchronized (contextLock) {
                resetVersion = contextResetVersion;
                if (notification.trigger() == Notification.Trigger.IMPULSE) {
                    snapshotBefore = List.copyOf(context);
                }
            }
            active = new Turn(notification, resetVersion);
            if (notification.trigger() == Notification.Trigger.IMPULSE) {
                // молчание после порыва не должно оставить в истории ни его
                // промпта, ни потраченных на него воспоминаний
                active.contextBefore = snapshotBefore;
                active.originBefore = contextOrigin.get();
                active.undoOutside = outsideContext.get();
            }
        }
        Turn turn = active;
        // откуда чат и кому этот ход отвечает: снимается один раз на вход и для
        // зрителя, и для разговора, который из него выйдет
        Origin from = notification.chatId() == 0 ? null : chatOrigin.apply(notification.chatId());
        audience = audienceOf(notification, from);
        if (!resuming) {
            // «тебе написали» открытый чат заменяет собой: в нём и так всё видно.
            // А вот «снимок готов, вот имя файла» в переписке не написано нигде —
            // выбросив этот текст, мы оставили бы её ждать того, что уже случилось
            String opened = openImmediately(notification).orElse("");
            String text;
            if (opened.isEmpty()) {
                text = notification.text();
            } else if (notification.ownText()) {
                text = notification.text() + "\n\n" + opened;
            } else {
                text = opened;
            }
            String suffix = surroundings.apply(notification);
            String around = suffix == null || suffix.isBlank() ? "" : "\n" + suffix.strip();
            Message screen = Message.user(text + "\nCurrent time: " + Instant.now() + " UTC" + around);
            synchronized (contextLock) {
                ContextHygiene.appendContext(context, screen);
            }
            // метка снимается здесь, а не когда уведомление создано: событие из
            // очереди иначе приписало бы свой чат чужому разговору, который ещё
            // не сохранён, а новый контекст остался бы без метки вовсе
            if (from != null) {
                noteOrigin(from);
            }
        }
        return turn;
    }

    // Пустой ответ с finish_reason=content_filter — вердикт входной
    // безопасности, а не забывчивость. Утро 18.11 показало, что он
    // выпадает и на тот же самый текст минутой позже (отказ 09:31:48,
    // успех 09:32:47 при идентичном промпте), поэтому один повтор того
    // же запроса стоит денег, но не бьётся в стенку. Больше одного —
    // снова стенка: платится весь контекст.
    private ChatResponse retryAfterPolicyFilter(Turn turn, Notification notification, Toolbox tools,
                                                String toolChoice, ChatResponse initial) {
        if (!initial.toolCalls().isEmpty() || !filteredByPolicy(initial)
                || turn.filterRetried || stopping.getAsBoolean()) {
            return initial;
        }
        turn.filterRetried = true;
        log.warn("Отказ контент-фильтром на шаге 0 ({} токенов) — повторяю шаг без вклейки памяти",
                initial.totalTokens());
        // Страницы дневника — единственное, что этот ход принёс сам и что
        // он умеет снять: повтор без них идёт уже другим запросом, а не
        // дословно тем, который фильтр забраковал (вечер 18.11: 21 679
        // токенов дважды подряд). Ответить без воспоминаний лучше, чем
        // промолчать из-за отказа, а снятые страницы вернутся в выборку.
        undoRecall(turn);
        pause.accept(filterRetryPause);
        if (stopping.getAsBoolean()) {
            return initial;
        }
        ChatResponse retried = llm.chat(systemPrompt.get() + aboutPerson.apply(notification.personId()),
                context(), tools.asJson(), toolChoice);
        turn.tokens += retried.totalTokens();
        log.warn("Повтор: finish_reason={}, вызовов {}, токенов {}, за ход всего {}",
                retried.finishReason(), retried.toolCalls().size(), retried.totalTokens(), turn.tokens);
        return retried;
    }

    private boolean handleEmptyStep(Turn turn, ChatResponse response, int step) {
        // пустота пустоте рознь: без finish_reason в журнале остаётся
        // только номер шага, а отказ фильтра неотличим от «поболтала»
        String reason = response.finishReason();
        log.warn("Модель не вызвала ни одного инструмента: шаг {}, finish_reason={}, текста {} симв., "
                        + "токенов {}",
                step, reason.isBlank() ? "нет" : reason, response.text().length(), response.totalTokens());
        if (filteredByPolicy(response)) {
            // это не забывчивость, а вердикт: напоминание под required
            // лишь умножит счёт, а повтор выше уже был свой
            log.warn("Модель отказала контент-фильтром — ход прекращён{}",
                    turn.filterRetried ? " и после повтора" : "");
            undoRecall(turn);
            finishTurn(turn, step + 1, false);
            return true;
        }
        if (++turn.emptySteps >= MAX_EMPTY_STEPS) {
            // страховка от любой другой молчаливой петли, а не только от фильтра
            log.warn("Подряд {} шагов без вызова инструментов — ход прекращён", turn.emptySteps);
            finishTurn(turn, step + 1, false);
            return true;
        }
        // Черновик остаётся в истории: на следующем шаге модель обязана
        // вызвать то, что замыслила. Без своего текста она выбирала заново:
        // 23:57:55 — «intention: поставить реакцию на последние сообщения»,
        // а шаг 1 под required ответил wait. В пересказ дневника этот блок
        // не уезжает: её заметки о намерениях снимает withoutMentalNotes.
        synchronized (contextLock) {
            if (!response.text().isBlank()) {
                context.add(response.firstMessage().orElseThrow());
            }
            // ответ текстом действием не является — напоминаем, и до конца
            // хода текст запрещён: каждый следующий шаг обязан содержать вызов
            ContextHygiene.appendContext(context, Message.user(ContextHygiene.BE_TOOL_CENTRIC));
        }
        turn.forceToolCall = true;
        return false;
    }

    private boolean handlePartialFailure(Turn turn, Notification notification, ChatResponse response,
                                         List<ToolCall> calls, Toolbox.PartialFailure failure, int step) {
        // Earlier actions are real: retain the complete tool protocol and do not replay them.
        ContextHygiene.removeSpentOpen(notification, calls, failure.results());
        synchronized (contextLock) {
            context.add(response.firstMessage().orElseThrow());
            for (Message result : failure.results()) {
                ContextHygiene.appendContext(context, result);
            }
        }
        if (!failure.visibleAction().isEmpty()) {
            turn.lastAction = failure.visibleAction();
        }
        if (failure.replyDelivered()) {
            turn.replyDelivered = true;
        }
        List<ToolCall> executedCalls = calls.subList(0, Math.min(failure.executedCount(), calls.size()));
        if (stepFinishes(notification, executedCalls, failure.visibleAction(), failure.replyDelivered())) {
            finishTurn(turn, step + 1, response.totalTokens() >= contextTokenLimit);
            return true;
        }
        if (failure.getCause() instanceof RepeatRejectedException) {
            if (turn.repeatRetried) {
                log.info("Повторная переформулировка отклонена антиповтором — завершаю ход");
                finishTurn(turn, step + 1, response.totalTokens() >= contextTokenLimit);
                return true;
            }
            turn.repeatRetried = true;
        }
        if (response.totalTokens() >= contextTokenLimit) {
            finishTurn(turn, step + 1, true);
            return true;
        }
        synchronized (contextLock) {
            ContextHygiene.appendToLast(context, ContextHygiene.PARTIAL_NOTE_PREFIX + failure.getMessage());
        }
        return false;
    }

    private boolean handleLowQuality(Turn turn, ChatResponse response, LowQualityException failure, int step) {
        if (failure instanceof RepeatRejectedException) {
            if (turn.repeatRetried) {
                log.info("Повторная переформулировка отклонена антиповтором — завершаю ход");
                finishTurn(turn, step + 1, response.totalTokens() >= contextTokenLimit);
                return true;
            }
            turn.repeatRetried = true;
        }
        // откат: сообщение модели в контекст не попадает, вместо него — подсказка
        log.info("Ответ низкого качества, пробуем иначе: {}", failure.getMessage());
        synchronized (contextLock) {
            ContextHygiene.appendContext(context, Message.user(failure.getMessage()));
        }
        if (response.totalTokens() >= contextTokenLimit) {
            log.warn("Контекст переполнен, а подходящий ответ не найден — сбрасываем");
            finishTurn(turn, step + 1, true);
            return true;
        }
        return false;
    }

    private void finishTurn(Turn turn, int steps, boolean overflow) {
        reportCost(turn.startedAt, turn.tokens, steps);
        if (overflow) {
            onContextOverflow.run();
        }
        endTurn(turn);
        active = null;
    }

    /** Ход закончился: запоминаем видимое действие и откатываем холостой порыв. */
    private void endTurn(Turn turn) {
        if (!turn.lastAction.isEmpty()) {
            // молчание разговором не было: эти часы читают планировщик порывов и
            // решение лечь спать, — холостой порыв, обнулив их, сам же себя и
            // запрещал на полчаса вперёд, а перед сном не давал уснуть
            lastTalkAction = turn.lastAction;
            lastTalk = Instant.now();
            if (!turn.notification.unprompted()) {
                // её собственное слово — не обмен: сон по нему не откладывается
                lastAnswer = lastTalk;
            }
        }
        if (turn.contextBefore != null && turn.lastAction.isEmpty()) {
            rollbackIdleImpulse(turn);
        }
        if (turn.notification.trigger() == Notification.Trigger.GREETING && turn.replyDelivered) {
            onGreetingDelivered.accept(turn.notification);
        }
    }

    /**
     * Холостой порыв убирается целиком: его промпт, его шаги и то, что он успел
     * истратить вне контекста — выданные воспоминания и показанные снимки чата.
     */
    private void rollbackIdleImpulse(Turn turn) {
        List<Message> was = turn.contextBefore;
        boolean rolledBack;
        synchronized (contextLock) {
            rolledBack = context.size() >= was.size() && context.subList(0, was.size()).equals(was);
            if (rolledBack) {
                context.clear();
                context.addAll(was);
                contextOrigin.set(turn.originBefore);
            }
        }
        if (rolledBack) {
            log.info("Холостой порыв убран из истории, шагов {}", turn.step);
        } else {
            // контекст за это время пересобрали (например, вынесли в дневник):
            // возвращать прежний — значит воскресить уже сохранённый разговор
            log.info("Холостой порыв не откатывается: история уже другая");
        }
        // отметки «это уже вспоминалось» и «это уже было в снимке чата» снимаются
        // в любом случае: истраченное на несостоявшийся порыв не должно молчать
        // до конца дня только потому, что контекст успели пересобрать
        turn.undoOutside.run();
    }

    private static boolean isExplicitFinish(ToolCall call) {
        return Toolbox.FINISHING.contains(call.name()) || Toolbox.TERMINAL.contains(call.name());
    }

    /**
     * Порыв заканчивается на первом видимом действии: чат уже открыт, и
     * отправка не должна стоить дороже молчания. Приветствие заканчивается
     * после фактической доставки реплики. В обычном разговоре ход
     * продолжается — там реплики складываются в беседу, кроме случаев, когда
     * дверь закрыта: после блокировки не с кем говорить.
     */
    private static boolean stepFinishes(Notification notification, List<ToolCall> executedCalls,
                                        String visibleAction, boolean replyDelivered) {
        return executedCalls.stream().anyMatch(TurnExecutor::isExplicitFinish)
                || (notification.trigger() == Notification.Trigger.IMPULSE && !visibleAction.isEmpty())
                || (notification.trigger() == Notification.Trigger.GREETING && replyDelivered);
    }

    /**
     * Во что обошёлся один разговор. Без этой строки понять, сколько стоит
     * ответить человеку, можно только по счёту у поставщика в конце месяца.
     */
    private static void reportCost(long startedAt, long tokens, int steps) {
        log.info("Ход закончен: {} c, шагов {}, израсходовано {} токенов",
                (System.currentTimeMillis() - startedAt) / 1000, steps, tokens);
    }

    /**
     * Если уведомление предлагает единственное действие «открыть» без параметров,
     * выполняем его сразу. Модель открывает чат в ста случаях из ста, и спрашивать
     * об этом — лишнее обращение к ней на каждое сообщение.
     */
    private Optional<String> openImmediately(Notification notification) {
        var tools = notification.tools().all();
        if (tools.size() != 1) {
            return Optional.empty();
        }
        Tool only = tools.iterator().next();
        if (!"open".equals(only.name()) || !only.parameters().path("properties").isEmpty()) {
            return Optional.empty();
        }
        try {
            log.debug("Открываю чат сразу, не спрашивая модель");
            // инструменты, которые откроет чат, попадают в набор уведомления —
            // вместе с ним они и исчезнут
            List<Tool> appeared = new ArrayList<>();
            String opened = only.call(only.parameters().objectNode(), appeared::add);
            if (opened == null || opened.isBlank()) {
                return Optional.empty();
            }
            notification.tools().remove("open");
            appeared.forEach(notification.tools()::add);
            return Optional.of(opened);
        } catch (RuntimeException e) {
            log.warn("Не удалось открыть чат сразу: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Кому этот ход показывает память.
     * <p>
     * Личка владельца — единственное место, где её секреты открываются; событие не
     * из переписки зрителя не имеет вовсе, и ему остаётся только общее. У личного
     * чата идентификатор совпадает с идентификатором человека, поэтому ответ, у
     * которого чата нет, всё равно кому-то принадлежит.
     */
    private Audience audienceOf(Notification notification, Origin from) {
        return new Audience(notification.chatId() != 0 ? notification.chatId() : notification.personId(),
                trustOf.apply(notification.personId()),
                from != null && from.source() == Source.OWNER_DM);
    }

    /**
     * Воспоминания встают перед последним сообщением человека — как будто
     * вспомнилось до ответа.
     *
     * @return чем оборачивать откат, если вклеено было что-то, иначе {@code null}
     */
    private RecallSnapshot recallIntoContext() {
        int at;
        List<Message> snapshot;
        synchronized (contextLock) {
            at = ContextHygiene.recallTarget(context);
            if (at < 0) {
                return null;
            }
            snapshot = List.copyOf(context);
        }
        // список вспомненного снимается до вызова: память добавляет в него свои
        // отметки, и вернуть потом будет уже не к чему
        Set<Long> before = memory.markInjected();
        String recalled = memory.recall(snapshot, audience);
        if (recalled.isEmpty()) {
            return null;
        }
        synchronized (contextLock) {
            if (at >= context.size()) {
                return null;
            }
            Message last = context.get(at);
            context.set(at, last.withContent(recalled + last.content()));
            return new RecallSnapshot(at, last, before);
        }
    }

    /**
     * Отказ входной безопасности: ответ пришёл (HTTP 200), но в нём ни текста,
     * ни вызовов, а причина названа в {@code finish_reason}.
     */
    private static boolean filteredByPolicy(ChatResponse response) {
        return response.finishReason().startsWith("content_filter");
    }

    /**
     * Ход, зарубленный фильтром на шаге 0, ничего не сделал и ничего не показал:
     * вклеенные страницы дневника надо снять и из истории, и из списка
     * «уже вспоминалось». Иначе они лежат мёртвым грузом до переполнения
     * контекста и больше никогда не всплывут — память считает их показанными.
     * <p>
     * Порыву это не мешает: откат холостого порыва сверяет только начало истории
     * до его начала, а вклейка всегда лежит в конце — в том сообщении, которое
     * положил этот же ход. Возврат к {@code original()} возвращает ровно то, что
     * было записано в снимок истории, поэтому прежний сторож «не трогать порыв»
     * только мешал снять вклейку до повтора.
     */
    private void undoRecall(Turn turn) {
        RecallSnapshot was = turn.recallSnapshot;
        if (was == null) {
            return;
        }
        synchronized (contextLock) {
            if (was.index() < context.size()) {
                context.set(was.index(), was.original());
            }
        }
        memory.restoreInjected(was.injectedBefore());
        turn.recallSnapshot = null;
        log.info("Вклейку памяти снято: страниц дневника в истории не осталось");
    }

    /** wait и pause доступны всегда: иначе ход невозможно закончить. */
    private Toolbox withFinishingTools(Toolbox notificationTools) {
        Toolbox tools = new Toolbox();
        // правами владеет постоянный набор: чат, открытый по ходу дела, не должен
        // вернуть то, что владелец снял
        tools.actionsAllowed(alwaysAvailable.allowsActions() && notificationTools.allowsActions());
        alwaysAvailable.all().forEach(tools::add);
        notificationTools.all().forEach(tools::add);
        tools.add(Tool.simple("wait", "Wait until further notifications", arguments -> "Success"));
        tools.add(Tool.simple("pause", "Pauses the conversation", arguments -> "Success"));
        return tools;
    }
}
