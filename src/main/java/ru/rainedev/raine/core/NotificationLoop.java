package ru.rainedev.raine.core;

import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.LlmFailure;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.memory.Audience;
import ru.rainedev.raine.memory.Memory;
import ru.rainedev.raine.memory.Origin;

/**
 * Ядро поведения: очередь уведомлений и обработка каждого до тех пор,
 * пока Raine не решит, что делать больше нечего.
 * <p>
 * Ход всегда заканчивается вызовом {@code wait} или {@code pause}. Ответ
 * обычным текстом действием не считается: его никто не увидит, и модели
 * об этом напоминают.
 */
public final class NotificationLoop {

    private static final Logger log = LoggerFactory.getLogger(NotificationLoop.class);

    /** Сколько раз возвращаться к уведомлению, пока не вернётся сеть. */
    private static final int MAX_RETRIES = 5;

    /** Пауза между такими возвращениями: сеть здесь пропадает на минуты, не на секунды. */
    private Duration retryPause = Duration.ofSeconds(60);

    /**
     * Дальше не ждать: занятая модель оттаивает десятками минут, а пять попыток
     * по минуте покрывали только самый короткий сбой. В логе 22.10 сообщение
     * владельца упёрлось в 503 и было брошено через двенадцать минут, хотя
     * эндпоинт снова отвечал через девять после этого.
     */
    private static final Duration RETRY_PAUSE_CEILING = Duration.ofMinutes(10);

    /** Сигнал «пора заканчивать»: кладётся в очередь, чтобы разбудить ожидание. */
    private static final Notification STOP = new Notification("", new Toolbox());

    private volatile boolean stopping;
    private final CountDownLatch stopped = new CountDownLatch(1);

    /** Как часто в тишине переспрашивать себя, не пора ли отдохнуть. */
    private Duration idleCheck = Duration.ofMinutes(1);

    /**
     * Подсказка на каждом шаге: чем можно закончить ход. Память сюда не
     * предлагается — вспоминание решает код, а не напоминание.
     */
    static final String NEXT_ACTION_PREFIX = ContextHygiene.NEXT_ACTION_PREFIX;

    /** Записка после частичного сбоя: часть действий уже состоялась. */
    static final String PARTIAL_NOTE_PREFIX = ContextHygiene.PARTIAL_NOTE_PREFIX;

    /**
     * Служебные строки, которые цикл добавляет в историю. Пересказ дневника
     * вырезает их по списку: новая приписка, не попавшая сюда, однажды уедет
     * в дневник как слова разговора.
     */
    public static List<String> serviceInsertions() {
        return ContextHygiene.serviceInsertions();
    }

    /**
     * Копия истории без пингов, их черновиков и служебных подсказок следующего
     * шага. Исходный контекст не правится: его читают пересказ дневника,
     * трёхдневная сводка памяти и запрос эмбеддингов.
     */
    public static List<Message> withoutServedPings(List<Message> history) {
        return ContextHygiene.withoutServedPings(history);
    }

    private final LinkedBlockingDeque<Notification> queue = new LinkedBlockingDeque<>();
    private final StrandedQueue<TurnExecutor.Turn> stranded = new StrandedQueue<>();
    private final TurnExecutor turns;

    /** Сколько раз подряд текущее уведомление уже спотыкалось о пропавшую сеть. */
    private int retries;
    private Notification retrying;

    private boolean suspended;
    private BiConsumer<Notification, RuntimeException> onFailure = (n, e) -> {};

    /**
     * Что сделать с чатом уведомления, которое потеряно навсегда. Само по себе
     * потерянное уведомление не видно: чат открыт, значит прочитан, и при
     * следующем запуске догон его не найдёт.
     */
    private volatile Consumer<Notification> backToUnread = notification -> {};

    /** Чем обернулся отказ: новая попытка, ожидание пока эндпоинт оживёт, или потеря. */
    private enum Loss { RETRY, PARKED, LOST }

    private volatile Rest rest;

    /** Ход закончился — она отложила телефон. */
    private Runnable onIdle = () -> { };

    /** Перед выходом потока цикла: куда перенести недосказанный разговор. */
    private Runnable onLoopStopped = () -> { };

    /** Что сделать, когда ход закончен. Слушателей несколько: закрыть чаты, снять признак порыва. */
    private final List<Consumer<Notification>> onNotificationDone = new ArrayList<>();

    @FunctionalInterface
    public interface SystemPrompt {
        String text();
    }

    public NotificationLoop(LlmClient llm, SystemPrompt systemPrompt, Toolbox alwaysAvailable, long contextTokenLimit) {
        this.turns = new TurnExecutor(llm, systemPrompt::text, alwaysAvailable, contextTokenLimit,
                () -> stopping, this::sleep);
    }

    public void onGreetingDelivered(Consumer<Notification> listener) {
        turns.onGreetingDelivered(listener);
    }

    public void onNotificationFailed(BiConsumer<Notification, RuntimeException> action) {
        onFailure = action;
    }

    /** Кому возвращать чаты уведомлений, до которых не дошла очередь. */
    public void backToUnread(Consumer<Notification> action) {
        backToUnread = action;
    }

    public void onContextOverflow(Runnable action) {
        turns.onContextOverflow(action);
    }

    /** Куда позвонить, когда контекст выброшен: снимки чатов пора забыть. */
    public void onContextCleared(Runnable action) {
        turns.onContextCleared(action);
    }

    public void memory(Memory memory) {
        turns.memory(memory);
    }

    public void aboutPerson(LongFunction<String> suffix) {
        turns.aboutPerson(suffix);
    }

    /** Откуда брать окружение хода: время суток и погоду. */
    public void surroundings(Supplier<String> suffix) {
        turns.surroundings(suffix);
    }

    /** Откуда брать окружение хода с учётом того, кто и зачем его начал. */
    public void surroundings(Function<Notification, String> suffix) {
        turns.surroundings(suffix);
    }

    /**
     * Начал ли текущий ход этот человек. Нужно решениям, которым важен
     * инициатор: подписка на канал и письмо незнакомому по наводке владельца
     * разрешаются в его ходу, а не по тому, какой чат сейчас открыт.
     */
    public boolean startedBy(long personId) {
        return turns.startedBy(personId);
    }

    public void chatOrigin(LongFunction<Origin> origin) {
        turns.chatOrigin(origin);
    }

    public void trustOf(LongFunction<Integer> level) {
        turns.trustOf(level);
    }

    /** Чат вошёл в контекст: метка разговора становится не мягче его. */
    public void noteOrigin(Origin origin) {
        turns.noteOrigin(origin);
    }

    public Origin contextOrigin() {
        return turns.contextOrigin();
    }

    /** Кому этот ход показывает память. */
    public Audience audience() {
        return turns.audience();
    }

    public void rest(Rest rest) {
        this.rest = rest;
    }

    public void onIdle(Runnable action) {
        this.onIdle = action;
    }

    /**
     * Просит закончить: начатый ход доводится до конца, новые не берутся.
     * Обрывать разговор на полуслове нельзя — то, что уже сказано, ещё
     * не сохранено, и человек останется с недописанной фразой.
     */
    public void stop() {
        stopping = true;
        Rest currentRest = rest;
        if (currentRest != null) {
            currentRest.stop();   // если она спит до утра, будим: закрываемся
        }
        queue.addFirst(STOP);   // будим ожидание, если она стоит в тишине
    }

    /** @return успела ли закончить сама */
    public boolean awaitStopped(Duration limit) {
        try {
            return stopped.await(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Что делает поток цикла перед самым выходом: переносит разговор в память. */
    public void onLoopStopped(Runnable action) {
        this.onLoopStopped = action;
    }

    /**
     * Поток цикла сворачивает работу. Разговор в память переносит он сам:
     * история живёт здесь, и тот, кто ждёт останова из другого потока, не имеет
     * права её читать или чистить, пока ход ещё идёт.
     */
    private void finish() {
        try {
            onLoopStopped.run();
        } catch (RuntimeException e) {
            log.warn("Разговор при остановке не доехал в дневник: {}", e.getMessage());
        }
    }

    /** Для проверок: как долго молчание считается тишиной. */
    void idleCheck(Duration howOften) {
        this.idleCheck = howOften;
    }

    /** Для проверок: сколько ждать, прежде чем вернуться к уведомлению. */
    void retryPause(Duration pause) {
        this.retryPause = pause;
    }

    void strandedProbePause(Duration pause) {
        stranded.strandedProbePause(pause);
    }

    void strandedTtl(Duration ttl) {
        stranded.strandedTtl(ttl);
    }

    void clock(Clock clock) {
        stranded.clock(clock);
    }

    /** Для проверок: повтор после отказа фильтра не должен стоить секунды теста. */
    void filterRetryPause(Duration pause) {
        turns.filterRetryPause(pause);
    }

    /** Для проверок: отмотать часы последнего разговора — ждать по-настоящему нельзя. */
    void windBackLastTalk(Duration by) {
        turns.windBackLastTalk(by);
    }

    /**
     * Что ещё откатывать, когда порыв кончился молчанием: память помнит, что
     * уже выдавала, а экран чата — что уже показывал. Оба знания переживают
     * откат контекста, если про них забыть.
     */
    public void idleImpulseSnapshot(Supplier<Runnable> capture) {
        turns.idleImpulseSnapshot(capture);
    }

    public void onNotificationDone(Consumer<Notification> action) {
        this.onNotificationDone.add(action);
    }

    public void submit(Notification notification) {
        queue.addLast(notification);
    }

    /** Срочное уведомление — попадёт в начало очереди. */
    public void submitFirst(Notification notification) {
        queue.addFirst(notification);
    }

    /** Убирает устаревшие уведомления — например, когда чат уже открыт вручную. */
    public void discardMatching(String substring) {
        stranded.discardMatching(substring,
                () -> queue.removeIf(notification -> notification.text().contains(substring)));
    }

    /** Сколько уведомлений ждёт разбора. */
    public int queued() {
        return queue.size();
    }

    /** Сколько так и не дождались ответа — но ещё не забыты. */
    int strandedCount() {
        return stranded.strandedCount();
    }

    /**
     * Живой разговор, спать нельзя: в очереди непрочитанное, есть то, что не
     * дождалось ответа, или она недавно отвечала тому, кто написал. Отсчитывает
     * Rest перед уходом в ночь.
     * <p>
     * Ход без видимого действия разговором не был: молчаливый {@code wait} на
     * пост из канала держал бы её на ногах каждые полчаса — вплоть до предела
     * терпения. Её собственные слова — порыв написать первой, прощание на ночь,
     * приветствие с утра — тоже: их никто не ждёт, а прощание, отмерившее ей
     * ещё десять минут бодрствования, само и будил её до полночи.
     */
    public boolean talkAlive() {
        return !queue.isEmpty() || turns.hasActive() || stranded.hasStrandedOrProbe()
                || turns.answeredAgo(TurnExecutor.TALK_GRACE);
    }

    /** Порывы — и разговорный, и в свой канал — молчат, пока переписка жива. */
    public boolean talkedRecently() {
        return turns.talkedRecently();
    }

    public List<Message> context() {
        return turns.context();
    }

    /** Краткий статус последнего завершённого разговора для спонтанного порыва. */
    public String lastTalkStatus() {
        return turns.lastTalkStatus();
    }

    public void clearContext() {
        turns.clearContext();
    }

    /** Бесконечный цикл. Прерывается только остановкой потока. */
    public void run() {
        try {
            runUntilStopped();
        } finally {
            // снимаем флаг прерывания на время возврата отложенных чатов,
            // чтобы ожидание ответа TDLib не сорвалось сразу
            boolean interrupted = Thread.interrupted();
            try {
                abandonAllStranded("бот остановился");
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                stopped.countDown();
            }
        }
    }

    private void runUntilStopped() {
        while (!Thread.currentThread().isInterrupted()) {
            Notification taken = null;
            StrandedQueue.Stranded<TurnExecutor.Turn> probing = null;
            try {
                Rest currentRest = rest;
                if (currentRest != null) {
                    // отходит перед тем, как взяться за уведомление: накопившееся
                    // прочитается разом, как это и бывает у человека
                    currentRest.maybeRest();
                }
                // ждём не бесконечно: разговор затих — значит через минуту снова
                // проверим, не пора ли спать. Иначе разбуженная среди ночи она
                // так и осталась бы на ногах до утра, пока ей не напишут ещё раз
                Notification notification;
                if (retrying != null) {
                    notification = retrying;
                    retrying = null;
                } else {
                    notification = queue.poll(stranded.pollTimeoutMillis(idleCheck),
                            TimeUnit.MILLISECONDS);
                }
                if (stopping) {
                    log.info("Заканчиваю: новых уведомлений больше не беру");
                    finish();
                    return;
                }
                if (notification == null) {
                    expireStranded();
                    if (suspended) {
                        abandonAllStranded("запросы приостановлены");
                        continue;
                    }
                    probing = stranded.takeDueStranded();
                    if (probing != null) {
                        turns.resumeIfValid(probing.turn());
                        process(probing.notification());
                        retries = 0;
                        stranded.finishProbeSuccess();
                        releaseStranded();
                        notifyDone(probing.notification());
                        onIdle.run();
                        continue;
                    }
                    continue;
                }
                taken = notification;
                if (suspended) {
                    onFailure.accept(notification, new IllegalStateException("Запросы приостановлены до перезапуска после ошибки оплаты/доступа"));
                    notifyDone(notification);
                    giveUp(notification, "запросы приостановлены");
                    continue;
                }
                process(notification);
                retries = 0;
                releaseStranded();
                notifyDone(notification);
                onIdle.run();
            } catch (InterruptedException e) {
                if (probing != null) {
                    stranded.requeueProbeOnInterrupt(probing);
                }
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                if (Fatal.check(e)) {
                    finish();
                    return;
                }
                if (probing != null) {
                    if (handleProbeFailure(probing, e)) {
                        return;
                    }
                    continue;
                }
                Loss loss = retryLater(taken, e);
                if (loss == Loss.RETRY) {
                    continue;
                }
                log.error("Не удалось обработать уведомление", e);
                if (taken != null) {
                    try { onFailure.accept(taken, e); }
                    catch (RuntimeException saveFailure) { log.error("Не удалось сохранить необработанное уведомление", saveFailure); }
                    notifyDone(taken);
                }
                if (loss == Loss.LOST) {
                    giveUp(taken, "ход не получился");
                }
                turns.clearActive();
                retries = 0;
                if (e instanceof LlmFailure failure && failure.requiresOperator()) {
                    suspended = true;
                    abandonAllStranded("запросы приостановлены");
                    log.error("Запросы приостановлены: проверьте баланс/доступ и перезапустите бота");
                }
                recoverFrom(e);
            }
        }
    }

    /** Обработка одного уведомления целиком — до wait/pause. */
    public void process(Notification notification) {
        turns.process(notification);
    }

    private void notifyDone(Notification notification) {
        for (var listener : onNotificationDone) {
            try {
                listener.accept(notification);
            } catch (RuntimeException e) {
                // уборка после хода не должна ронять цикл
                log.warn("Не удалось завершить ход: {}", e.getMessage());
            }
        }
    }

    /**
     * Куда подмешивать память: перед последним сообщением человека.
     *
     * @return индекс сообщения или -1, если подмешивать не во что
     */
    static int recallTarget(List<Message> context) {
        return ContextHygiene.recallTarget(context);
    }

    /**
     * Пропавшая сеть не должна стоить ей сообщения.
     * <p>
     * Клиент уже пробовал трижды подряд; здесь ожидания растут — минута, две,
     * четыре, дальше с потолком в десять, — потому что занятая модель оттаивает
     * десятками минут. Повтор продолжает тот же ход: контекст и шаг сохранены,
     * выполненные действия не делаются второй раз.
     *
     * @return чем обернулся отказ — новая попытка, отложение или потеря
     */
    private Loss retryLater(Notification notification, RuntimeException failure) {
        boolean network = failure instanceof UncheckedIOException;
        boolean busy = failure instanceof LlmFailure endpoint && endpoint.retryable();
        if (notification == null || !(network || busy) || stopping) {
            return Loss.LOST;
        }
        if (++retries > MAX_RETRIES) {
            log.error("Эндпоинт не отвечает за {} попыток — откладываю, пока не оживёт", MAX_RETRIES);
            retries = 0;
            strand(notification);
            return Loss.PARKED;
        }
        // Resume the existing turn and context: previous tool actions cannot be rolled back.
        retrying = notification;
        Duration pause = pauseBeforeAttempt(retryPause, retries);
        log.warn("{}, вернусь к уведомлению через {} с (попытка {} из {})",
                busy ? "модель занята" : "сеть недоступна", pause.toSeconds(), retries, MAX_RETRIES);
        sleep(pause);
        return Loss.RETRY;
    }

    /** Пауза перед попыткой: с каждой вдвое длиннее, но не больше потолка. */
    static Duration pauseBeforeAttempt(Duration base, int attempt) {
        return StrandedQueue.pauseBeforeAttempt(base, attempt, RETRY_PAUSE_CEILING);
    }

    static Duration pauseBeforeAttempt(Duration base, int attempt, Duration ceiling) {
        return StrandedQueue.pauseBeforeAttempt(base, attempt, ceiling);
    }

    /**
     * Отложить без ответа: ждёт, пока модель снова ответит хоть чему-нибудь.
     * В очереди такому не место — там оно сошло бы за новое и удвоило бы
     * реплику в контексте.
     */
    private void strand(Notification notification) {
        List<Notification> forgotten = stranded.strand(notification, turns.active());
        for (Notification notificationToForget : forgotten) {
            log.warn("Неотвеченных уже накопилось {}, самое давнее забываю", StrandedQueue.STRANDED_LIMIT);
            giveUp(notificationToForget, "неотвеченных больше " + StrandedQueue.STRANDED_LIMIT);
        }
    }

    /**
     * Уведомление потеряно: ответа на него не будет уже никогда, не только в
     * этом процессе. Чат, который под этим уведомлением открыли, Telegram
     * пометил прочитанным, и догон при следующем запуске его не увидит — поэтому
     * отметку надо снять.
     */
    private void giveUp(Notification notification, String reason) {
        if (notification == null) {
            return;
        }
        log.warn("Уведомление потеряно ({}): возвращаю чат в непрочитанные", reason);
        try {
            backToUnread.accept(notification);
        } catch (RuntimeException e) {
            // потерянное уведомление не должно ронять цикл
            log.error("Не удалось вернуть чат в непрочитанные", e);
        }
    }

    /** Эндпоинт ожил — возвращаем в очередь всё, что не досказали. */
    private void releaseStranded() {
        int count = stranded.releaseStranded(queue::addLast);
        if (count > 0) {
            log.info("Модель снова отвечает — возвращаю к разговору {} уведомл.", count);
        }
    }

    private void expireStranded() {
        for (Notification notification : stranded.expireStranded()) {
            giveUp(notification, "слишком долго не было ответа модели");
        }
    }

    private void abandonAllStranded(String reason) {
        for (Notification notification : stranded.abandonAllStranded()) {
            giveUp(notification, reason);
        }
    }

    Instant nextStrandedProbeAt() {
        return stranded.nextStrandedProbeAt();
    }

    private boolean handleProbeFailure(StrandedQueue.Stranded<TurnExecutor.Turn> probing, RuntimeException failure) {
        TurnExecutor.Turn savedTurn = turns.takeActive();
        retries = 0;
        if (stopping) {
            stranded.requeueProbeOnInterrupt(probing);
            finish();
            return true;
        }
        boolean retryable = failure instanceof UncheckedIOException
                || (failure instanceof LlmFailure endpoint && endpoint.retryable());
        StrandedQueue.ProbeFailureOutcome outcome = stranded.handleProbeFailure(probing, savedTurn, retryable);
        if (retryable) {
            if (outcome.expired()) {
                giveUp(probing.notification(), "слишком долго не было ответа модели");
            }
            if (outcome.nextPause() != null) {
                log.warn("Следующая проба отложенного уведомления через {} с", outcome.nextPause().toSeconds());
            }
        } else {
            log.error("Не удалось обработать отложенное уведомление", failure);
            if (!outcome.discarded()) {
                giveUp(probing.notification(), "ход не получился");
            }
            if (failure instanceof LlmFailure endpoint && endpoint.requiresOperator()) {
                suspended = true;
                log.error("Запросы приостановлены: проверьте баланс/доступ и перезапустите бот");
                abandonAllStranded("запросы приостановлены");
            }
            recoverFrom(failure);
        }
        return false;
    }

    /**
     * Ждёт паузу, но просыпается на остановку. Паузы растут, а время, отведённое
     * на штатное выключение, нет: десять минут сна переживают его, и ход
     * продолжился бы уже по закрывающемуся клиенту.
     */
    private void sleep(Duration pause) {
        long deadline = System.currentTimeMillis() + pause.toMillis();
        try {
            while (!stopping && !Thread.currentThread().isInterrupted()) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return;
                }
                Thread.sleep(Math.min(1000, remaining));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Испорченный контекст проще выбросить, чем чинить: с ним не проходит ни
     * один следующий запрос, и она молчала бы навсегда. Но «json» встречается
     * и в отказах, которые касаются самого эндпоинта, — живой разговор из-за
     * них терять незачем. Сбрасываем только когда отвергнут наш запрос.
     */
    private void recoverFrom(RuntimeException e) {
        if (e instanceof LlmFailure failure && failure.status() == 400
                && String.valueOf(failure.getMessage()).toLowerCase().contains("json")) {
            log.warn("Контекст повреждён, сбрасываем");
            // тот же сброс, что после дневника: вместе с сообщениями должны
            // уйти и пометки о том, что она уже видела в снимках чатов
            clearContext();
        }
    }
}
