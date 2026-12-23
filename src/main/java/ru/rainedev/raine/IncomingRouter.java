package ru.rainedev.raine;

import it.tdlight.jni.TdApi;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.config.LiveConfig;
import ru.rainedev.raine.core.NoticeWindow;
import ru.rainedev.raine.core.Notification;
import ru.rainedev.raine.core.NotificationLoop;
import ru.rainedev.raine.core.OwnChannel;
import ru.rainedev.raine.core.Rest;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.memory.Diary;
import ru.rainedev.raine.phone.ChatKind;
import ru.rainedev.raine.phone.Notifications;
import ru.rainedev.raine.telegram.Lockdown;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;
import ru.rainedev.raine.tools.TelegramTools;

/** Принимает события TDLib, фильтрует входящие, ведёт окно уведомлений и догон непрочитанного. */
final class IncomingRouter {

    private static final Logger log = LoggerFactory.getLogger(IncomingRouter.class);

    /** Столько чатов просматривается при запуске в поисках непрочитанного. */
    private static final int CATCH_UP_CHATS = 50;

    /** Насколько часто сообщение из заглушённого чата остаётся без внимания. */
    private static final double MUTED_IGNORE_CHANCE = 0.8;

    private final Config config;
    private final Random random;
    /** Скользящее окно уведомлений: пока в чат пишут, она к нему не идёт. */
    private final NoticeWindow notices;
    private final Supplier<Toolbox> newToolbox;

    /**
     * TDLib начинает закрываться сам, не спрашивая нас: при остановке процесса
     * его собственный обработчик может сработать раньше нашего. Обращаться
     * к закрывающемуся клиенту нельзя — вызов повисает на минуты.
     */
    private volatile boolean telegramClosing;
    private volatile Wiring wiring;

    /** Чьё сообщение она замечает: важное, чужое или то, что пришло без неё. */
    enum NoticeLane { IMPORTANT, OTHER, CAUGHT_UP }

    record Wiring(
            Telegram telegram,
            Lockdown lockdown,
            TelegramActions actions,
            TelegramTools tools,
            OwnChannel ownChannel,
            NotificationLoop loop,
            Rest rest,
            LiveConfig settings) { }

    IncomingRouter(Config config,
                   Random random,
                   NoticeWindow notices,
                   Supplier<Toolbox> newToolbox) {
        this.config = config;
        this.random = random;
        this.notices = notices;
        this.newToolbox = newToolbox;
    }

    void attach(Wiring wiring) {
        this.wiring = wiring;
    }

    boolean isTelegramClosing() {
        return telegramClosing;
    }

    void closeNotices() {
        notices.close();
    }

    void onAuthorizationState(TdApi.UpdateAuthorizationState update) {
        switch (update.authorizationState) {
            case TdApi.AuthorizationStateReady ignored -> log.info("Авторизация пройдена");
            case TdApi.AuthorizationStateClosing ignored -> {
                telegramClosing = true;
                log.info("Закрываемся...");
            }
            case TdApi.AuthorizationStateClosed ignored -> {
                telegramClosing = true;
                log.info("Закрыто");
            }
            case TdApi.AuthorizationStateLoggingOut ignored -> log.info("Выходим из аккаунта...");
            default -> log.debug("Состояние авторизации: {}",
                    update.authorizationState.getClass().getSimpleName());
        }
    }

    /** Состояние связи стоит видеть в логе: половина бед — с сетью, а не с ботом. */
    void onConnectionState(TdApi.UpdateConnectionState update) {
        switch (update.state) {
            case TdApi.ConnectionStateReady ignored -> log.info("Связь с Telegram есть");
            case TdApi.ConnectionStateConnecting ignored ->
                    log.info("Подключаюсь к Telegram... если надолго — проверь VPN или прокси");
            case TdApi.ConnectionStateConnectingToProxy ignored -> log.info("Подключаюсь через прокси...");
            case TdApi.ConnectionStateWaitingForNetwork ignored -> log.info("Жду сеть...");
            case TdApi.ConnectionStateUpdating ignored -> log.info("Догоняю пропущенное...");
            default -> log.debug("Состояние связи: {}", update.state.getClass().getSimpleName());
        }
    }

    /**
     * События Telegram разносит один поток, и он же доставляет ответы на наши
     * запросы. Спросить у него что-нибудь и подождать ответа прямо здесь —
     * значит остановить его навсегда: ответа он принести не сможет, потому что
     * ждёт сам себя. После такого клиент глохнет целиком, молча.
     * <p>
     * Поэтому здесь только то, что считается на месте, а всё остальное —
     * включая проверку круга общения — уходит на отдельный поток.
     */
    void onNewMessage(TdApi.UpdateNewMessage update) {
        Wiring w = this.wiring;
        if (w == null || w.loop() == null) {
            return;
        }
        TdApi.Message message = update.message;
        if (message.isOutgoing || message.sendingState != null || w.telegram().wasSentByMe(message.chatId, message.id)) {
            return;
        }

        long senderId = message.senderId instanceof TdApi.MessageSenderUser user ? user.userId : 0L;
        if (senderId == config.ownerId() && w.rest() != null && !isOwnerCommand(message, senderId)) {
            w.rest().wakeUp();   // сообщение владельца поднимает, даже если она отошла
        }
        Thread.ofVirtual().name("rin-incoming").start(() -> {
            try {
                receive(w, message, senderId);
            } catch (RuntimeException e) {
                log.error("Не удалось разобрать входящее", e);
            }
        });
    }

    private void receive(Wiring w, TdApi.Message message, long senderId) {
        log.debug("Входящее из чата {} от {}", message.chatId, senderId);
        // судим по чату, а не только по отправителю: в разрешённой группе пишут
        // и незнакомые, и это нормально — переписка там общая
        if (!w.lockdown().allows(w.telegram().chatCached(message.chatId), w.telegram().isContact(senderId))) {
            log.debug("Пропускаю сообщение из чата {} — он вне круга общения", message.chatId);
            return;
        }

        // канал, на который она не подписана, не должен становиться вечным
        // потоком уведомлений: TDLib присылает посты и просто просмотренного
        // канала, а просмотр по ссылке подпиской не является
        TdApi.Chat chat = w.telegram().chatCached(message.chatId);
        if (ChatKind.of(chat) == ChatKind.CHANNEL
                // свой канал она ведёт сама: подписка на него не проверяется
                && message.chatId != w.ownChannel().chatId()
                && !w.telegram().isChannelMember(message.chatId)) {
            log.debug("Пропускаю пост канала {} — подписки на него нет", message.chatId);
            return;
        }

        // заглушённый чат — просьба уделять ему меньше внимания, а не игнорировать
        // совсем: иначе о нём вообще ничего не узнать. Чтобы отсечь начисто,
        // чат убирают в архив
        if (w.telegram().isMuted(message.chatId) && random.nextDouble() < MUTED_IGNORE_CHANCE) {
            log.debug("Заглушённый чат {} — на этот раз пропускаю", message.chatId);
            return;
        }

        if (handledAsCommand(w, message, senderId)) {
            return;
        }
        notifyAbout(w, message, senderId, false);
    }

    /**
     * Сколько прождать, прежде чем уведомление до неё дойдёт. Это выдержка
     * скользящего окна ({@code NoticeWindow}): она отсчитывается заново от
     * каждого нового сообщения того же чата, но не дольше потолка окна.
     * <p>
     * Важное — папик и закреплённые чаты — ждёт ровно {@code notice_delay_seconds}
     * и ни секундой меньше: случайный провал в ноль превращал окно в лотерею и
     * лишал дебаунс смысла. Остальным нужна полоса «глянула на экране
     * блокировки», с обоими краями включительно: мгновенный ответ чужому
     * сообщению выдаёт бота. Догон непрочитанного не ждёт ничего — после
     * простоя экран уже виден, а пауза на каждый чат вешала бы очередь
     * на минуты.
     */
    static long noticeDelayMillis(NoticeLane lane, int ownerSeconds, int otherMin, int otherMax,
                                  RandomGenerator random) {
        if (lane == NoticeLane.CAUGHT_UP) {
            return 0;
        }
        if (lane == NoticeLane.IMPORTANT) {
            return Math.max(0, ownerSeconds) * 1000L;
        }
        int top = Math.max(0, otherMax);
        int bottom = Math.min(Math.max(0, otherMin), top);
        return top == 0 ? 0 : bottom * 1000L + random.nextLong((top - bottom) * 1000L + 1);
    }

    /**
     * Разбирает непрочитанное, накопившееся пока её не было.
     * <p>
     * Telegram не присылает уведомления о том, что пришло до запуска. Без этого
     * всё, написанное за ночь или за время простоя, остаётся незамеченным
     * навсегда — она просто не узнает, что ей писали.
     * <p>
     * Сюда попадают и чаты, которые она оставила непрочитанными сама, не сумев
     * ответить: открытый чат Telegram считает прочитанным, и без отметки то
     * сообщение пропало бы молча.
     */
    void catchUpOnUnread() {
        Wiring w = this.wiring;
        if (w == null) {
            return;
        }
        try {
            // от старых к новым: так разговор восстанавливается в том порядке,
            // в каком он шёл
            List<TdApi.Chat> chats = new ArrayList<>(w.telegram().chats(CATCH_UP_CHATS));
            Collections.reverse(chats);

            int found = 0;
            for (TdApi.Chat chat : chats) {
                if (!awaitsAnswer(chat) || chat.lastMessage == null
                        || chat.lastMessage.isOutgoing
                        || chat.lastMessage.sendingState != null
                        || w.telegram().wasSentByMe(chat.id, chat.lastMessage.id)) {
                    continue;
                }
                if (ChatKind.of(chat) == ChatKind.CHANNEL
                        && chat.id != w.ownChannel().chatId()
                        && !w.telegram().isChannelMember(chat.id)) {
                    continue;
                }
                long senderId = chat.lastMessage.senderId instanceof TdApi.MessageSenderUser user ? user.userId : 0L;
                if (!w.lockdown().allows(chat, w.telegram().isContact(senderId))) {
                    continue;
                }
                notifyAbout(w, chat.lastMessage, senderId, true);
                found++;
            }
            if (found > 0) {
                log.info("Пока меня не было, написали в {} чат(ов)", found);
            }
        } catch (RuntimeException e) {
            log.warn("Не удалось разобрать непрочитанное: {}", e.getMessage());
        }
    }

    /** Команды владельца — короткие служебные вопросы, ради них будить модель незачем. */
    boolean isOwnerCommand(TdApi.Message message, long senderId) {
        if (senderId != config.ownerId() || !(message.content instanceof TdApi.MessageText text)) {
            return false;
        }
        String command = text.text.text.strip().toLowerCase();
        return command.equals("/version");
    }

    private boolean handledAsCommand(Wiring w, TdApi.Message message, long senderId) {
        if (!isOwnerCommand(message, senderId)) {
            return false;
        }
        String answer = "Версия %s, Java %s, дневник: %d записей"
                .formatted(version(), Runtime.version().feature(), new Diary(config.diaryDir()).size());
        if (config.readOnly()) {
            // вне набора инструментов запись встречается только здесь: в безопасном
            // режиме её никто не проглотит, поэтому снимаем вызов сами
            log.info("Команда /version в режиме только чтения — ответ остаётся в журнале: {}", answer);
            return true;
        }
        w.actions().sendMessage(message.chatId, answer, message.id);
        log.info("Ответ на команду: {}", answer);
        return true;
    }

    private static String version() {
        String version = IncomingRouter.class.getPackage().getImplementationVersion();
        return version == null ? "из исходников" : version;
    }

    /**
     * @param caughtUp это догон непрочитанного: после простоя она экран уже
     *                 видела, и делать вид, что замечает сообщение спустя
     *                 полминуты, незачем
     */
    private void notifyAbout(Wiring w, TdApi.Message message, long senderId, boolean caughtUp) {
        TdApi.Chat chat = w.telegram().chat(message.chatId);

        // сообщение владельца и закреплённые чаты идут вне очереди: остальное
        // подождёт, а это — то, ради чего она вообще здесь
        boolean important = senderId == config.ownerId()
                || (behaviour(w).wakeOnPinnedChat() && w.telegram().isPinned(chat.id));

        ChatKind kind = ChatKind.of(chat);

        String text = switch (kind) {
            case DM -> Notifications.directMessage(chat);
            case GROUP -> Notifications.groupMessage(chat, w.telegram().nameOf(senderId), senderId);
            case CHANNEL -> chat.id == w.ownChannel().chatId()
                    ? Notifications.ownChannelPost(chat)
                    : Notifications.channelPost(chat);
        };

        // набор живёт вместе с уведомлением: инструменты одного чата не должны
        // оставаться доступными, когда разговор идёт уже в другом
        Toolbox available = newToolbox.get();
        available.add(w.tools().open(chat.id));

        // чат остаётся при уведомлении: не ответит — он снова повиснет
        // непрочитанным, и догон после перезапуска его найдёт
        Notification notice = new Notification(text, available).about(senderId).from(chat.id);

        NoticeLane lane = caughtUp ? NoticeLane.CAUGHT_UP
                : important ? NoticeLane.IMPORTANT : NoticeLane.OTHER;
        long window = noticeWindow(w, lane);
        Runnable deliver = () -> deliver(w, chat, notice, important);
        if (window <= 0) {
            deliver.run();
            return;
        }
        // выдержка скользящая: пока в чат дописывают, отсчёт идёт заново, и в
        // очередь уходит одно уведомление на всю пачку, а не по одному на реплику
        notices.defer(chat.id, window, deliver);
    }

    /**
     * Уведомление дошло до цикла. Всё, что по этому чату ещё стоит в очереди,
     * устарело: снимок чата покажет накопившееся целиком.
     */
    private void deliver(Wiring w, TdApi.Chat chat, Notification notice, boolean important) {
        w.loop().discardMatching(Notifications.openingTag(chat.id));
        if (important) {
            w.loop().submitFirst(notice);
            log.info("Уведомление из чата \"{}\" — вне очереди", chat.title);
        } else {
            w.loop().submit(notice);
            log.info("Уведомление из чата \"{}\" поставлено в очередь", chat.title);
        }
    }

    /** Сколько ждать именно этому уведомлению: цифра читается из живых настроек. */
    private long noticeWindow(Wiring w, NoticeLane lane) {
        Config current = w.settings() == null ? config : w.settings().current();
        return noticeDelayMillis(lane, current.noticeDelaySeconds(),
                current.noticeDelayOtherMinSeconds(), current.noticeDelayOtherMaxSeconds(), random);
    }

    /**
     * Чат, ответа на сообщение в котором не досталось, снова висит
     * непрочитанным. Telegram снимет отметку сам, стоит чат прочитать, так что
     * она не может остаться навсегда.
     */
    void backToUnread(Notification notification) {
        Wiring w = this.wiring;
        if (w == null || notification.chatId() == 0) {
            return;   // событие не из переписки: отмечать негде
        }
        TdApi.Chat chat = w.telegram().chat(notification.chatId());
        if (!stillUnanswered(chat)) {
            log.info("Чат \"{}\" уже ей отвечен — отметку не трогаю", chat.title);
            return;
        }
        w.actions().markUnread(notification.chatId());
        log.info("Чат \"{}\" снова непрочитанный: ответа на сообщение не было", chat.title);
    }

    /**
     * Отметку ставит только чат, где последним стоит чужое сообщение. Своё на
     * конце значит, что разговор пошёл дальше и она в нём сказала слово, а
     * поднимать переписку заново — значит ответить на вчерашнее сегодня.
     */
    static boolean stillUnanswered(TdApi.Chat chat) {
        return chat.lastMessage != null && !chat.lastMessage.isOutgoing;
    }

    /**
     * Ждёт ли чат ответа. Открытый чат Telegram считает прочитанным даже тогда,
     * когда она к нему не вернулась, — поэтому сюда попадает и отметка
     * «не прочитано», которую она оставляет за собой при таком отказе.
     */
    static boolean awaitsAnswer(TdApi.Chat chat) {
        return chat.unreadCount > 0 || chat.isMarkedAsUnread;
    }

    /** Повадки берутся из живых настроек: их правят чаще всего. */
    private Config.Behaviour behaviour(Wiring w) {
        return w.settings() == null ? config.behaviour() : w.settings().current().behaviour();
    }
}
