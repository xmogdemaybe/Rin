package ru.rainedev.raine.tools;

import com.fasterxml.jackson.databind.JsonNode;
import it.tdlight.jni.TdApi;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.CurrentStep;
import ru.rainedev.raine.core.ErrorNote;
import ru.rainedev.raine.core.Fatal;
import ru.rainedev.raine.core.Numbers;
import ru.rainedev.raine.core.OwnerLeads;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.phone.ChatKind;
import ru.rainedev.raine.phone.ChatScreen;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;

final class ChannelTools {

    private static final Logger log = LoggerFactory.getLogger(ChannelTools.class);

    private final Telegram telegram;
    private final TelegramActions actions;
    private final ChatScreen screen;
    private final AntiRepeat antiRepeat;
    private final OwnerLeads leads;
    private final Predicate<TdApi.Chat> allowed;
    private final LongSupplier writingChatId;
    private volatile boolean channelsPostingEnabled;
    private volatile LongPredicate canPostInChannel;
    private volatile Duration channelPostCooldown = Duration.ZERO;
    private volatile Supplier<Instant> clock = Instant::now;
    private final Map<Long, Instant> lastChannelPostAt = new ConcurrentHashMap<>();
    private volatile LongConsumer onChannelPublished = chatId -> { };

    ChannelTools(Telegram telegram, TelegramActions actions, ChatScreen screen,
                 AntiRepeat antiRepeat, OwnerLeads leads,
                 Predicate<TdApi.Chat> allowed, LongSupplier writingChatId) {
        this.telegram = telegram;
        this.actions = actions;
        this.screen = screen;
        this.antiRepeat = antiRepeat;
        this.leads = leads;
        this.allowed = allowed;
        this.writingChatId = writingChatId;
        this.canPostInChannel = telegram == null ? chatId -> true : telegram::canPostInChannel;
    }

    /** Разрешение владельца при запуске; само по себе не даёт прав в Telegram. */
    void channelsPosting(boolean enabled) {
        channelsPostingEnabled = enabled;
    }

    void canPostInChannel(LongPredicate check) {
        this.canPostInChannel = check == null ? chatId -> true : check;
    }

    void channelPostCooldown(Duration cooldown) {
        this.channelPostCooldown = cooldown == null ? Duration.ZERO : cooldown;
    }

    void clock(Supplier<Instant> clock) {
        this.clock = clock == null ? Instant::now : clock;
    }

    void onChannelPublished(LongConsumer listener) {
        this.onChannelPublished = listener == null ? chatId -> { } : listener;
    }

    boolean canPostToChannel(long chatId) {
        return channelsPostingEnabled && canPostInChannel.test(chatId);
    }

    /** Один текстовый пост в уже открытый канал, без повадок разговорной отправки. */
    Tool postToChannel(long chatId) {
        return postToChannel(chatId, () -> telegram.chatCached(chatId), id -> telegram.confirmedId(id));
    }

    /**
     * Прежние посты канала — в память повторов. Порыв сравнивает себя с тем, что
     * уже было напечатано, даже если канал с запуска процесса ни разу не открывали.
     */
    void seedChannelMemory(long chatId, List<String> posts) {
        for (String post : posts) {
            antiRepeat.remember(chatId, post);
        }
    }

    /**
     * Публикация по порыву в свой канал: тот же путь, что у тулзы, но канал не
     * открывается. Открытие сменило бы адрес ответа и высыпало ленту канала в
     * чужую переписку, а порыв живёт отдельным запросом.
     *
     * @throws ru.rainedev.raine.core.LowQualityException если пост похож на уже опубликованный
     */
    String publishToOwnChannel(long chatId, String text) {
        return publishToOwnChannel(chatId, text, () -> telegram.chatCached(chatId), telegram::confirmedId);
    }

    /** Ленивые зависимости позволяют проверить публикацию порыва без клиента Telegram. */
    String publishToOwnChannel(long chatId, String text, Supplier<TdApi.Chat> chat,
                               LongUnaryOperator confirmedId) {
        return publish(chatId, text, chat, confirmedId, false);
    }

    Tool postToChannel(long chatId, Supplier<TdApi.Chat> chat, LongUnaryOperator confirmedId) {
        return Tool.named("post_to_channel")
                .describedAs("Publishes one text-only post to the currently opened existing channel. "
                        + "One call = one post, at most 4096 UTF-16 characters. Telegram may refuse publication. "
                        + "If delivery is unconfirmed, check the channel and do not duplicate the post.")
                .requiredString("text", "Non-blank post text, at most 4096 UTF-16 characters")
                .mutating()
                .build(arguments -> {
                    if (CurrentStep.countOf("post_to_channel") > 1) {
                        return "You can only publish one post at a time. Nothing sent.";
                    }
                    var value = arguments == null ? null : arguments.get("text");
                    String text = value == null || !value.isTextual() ? null : value.textValue();
                    return publish(chatId, text, chat, confirmedId, true);
                });
    }

    /**
     * Один путь публикации для разговора и для порыва: флаг, адрес, круг общения,
     * проверка на повтор, отправка и подтверждение.
     *
     * @param requireOpened пост из разговора возможен только в открытом канале —
     *                      набор сохраняет тулзу прежнего чата при переходе в личку
     * @return что сказать модели: подтверждение публикации или почему ничего не отправлено
     */
    private String publish(long chatId, String text, Supplier<TdApi.Chat> chat,
                           LongUnaryOperator confirmedId, boolean requireOpened) {
        if (!channelsPostingEnabled) {
            return "Channel posting is disabled. Nothing sent.";
        }
        if (requireOpened && writingChatId.getAsLong() != chatId) {
            return "Open this channel before posting. Nothing sent.";
        }
        if (text == null || text.isBlank() || text.length() > 4096) {
            return "Text must be a non-blank string of at most 4096 UTF-16 characters. Nothing sent.";
        }
        try {
            TdApi.Chat target = chat.get();
            if (target == null || target.id != chatId || ChatKind.of(target) != ChatKind.CHANNEL) {
                return "This is not the opened channel. Nothing sent.";
            }
            if (!allowed.test(target)) {
                return "This channel is outside the allowed circle. Nothing sent.";
            }
        } catch (RuntimeException e) {
            Fatal.check(e);
            return channelPostingError(chatId,
                    "Channel check failed before sending. Nothing sent.", e.getMessage());
        }
        if (!canPostInChannel.test(chatId)) {
            return "You do not have permission to post in this channel. Nothing sent.";
        }
        if (requireOpened && channelPostCooldown != null
                && !channelPostCooldown.isZero() && !channelPostCooldown.isNegative()) {
            Instant last = lastChannelPostAt.get(chatId);
            if (last != null && Duration.between(last, clock.get()).compareTo(channelPostCooldown) < 0) {
                return "You posted to this channel very recently. Wait a bit before posting again. Nothing sent.";
            }
        }

        // канал она ведёт сама, и повторяться в нём так же заметно, как в разговоре
        antiRepeat.check(chatId, text);

        long temporaryId;
        try {
            temporaryId = actions.sendMessage(chatId, text, null);
        } catch (RuntimeException e) {
            Fatal.check(e);
            // Таймаут не доказывает, что Telegram не принял запрос.
            return channelPostingError(chatId,
                    "Send failed before acceptance was confirmed. Delivery is unknown; "
                            + "check the channel and do not duplicate the post.", e.getMessage());
        }
        if (temporaryId == 0) {
            return channelPostingError(chatId,
                    "Delivery is unknown; check the channel and do not duplicate the post.",
                    "Telegram returned no message id.");
        }
        long finalId;
        try {
            finalId = confirmedId.applyAsLong(temporaryId);
        } catch (RuntimeException e) {
            Fatal.check(e);
            return channelPostingError(chatId,
                    "Post accepted, but confirmation failed. Delivery is unknown; "
                            + "check the channel and do not duplicate the post.", e.getMessage());
        }
        if (finalId == 0) {
            return channelPostingError(chatId, "Telegram reported that the post failed.",
                    "The post was not published.");
        }
        if (finalId == temporaryId) {
            return "Post accepted, but delivery is not yet confirmed (temporary message_id="
                    + temporaryId + "). Check the channel; do not duplicate the post.";
        }
        // в память повтор ушёл ещё на проверке: тут остаётся только не печатать
        // этот пост второй раз в снимке канала
        if (screen != null) {
            screen.markSent(chatId, finalId);
        }
        lastChannelPostAt.put(chatId, clock.get());
        onChannelPublished.accept(chatId);
        return "Post published. message_id=" + finalId;
    }

    private static String channelPostingError(long chatId, String status, String reason) {
        String note = ErrorNote.of(reason);
        log.warn("Публикация в канале {}: {} {}", chatId, status, note);
        return status + " " + note;
    }

    /**
     * Подписка на канал. Отдельная тулза, а не часть открытия чата: посмотреть
     * канал по ссылке можно и без подписки, а подписка — видимое действие,
     * аккаунт появляется в списке подписчиков, и решать его должен владелец.
     */
    Tool joinChannel() {
        return Tool.named("join_channel")
                .describedAs("Subscribes to a public channel by chat_id so its new posts reach you. "
                        + "Channels only — groups are refused. Take chat_id from search_chats or from a "
                        + "<telegram_object> block. Do it when the owner pointed you at the channel or asked "
                        + "you to subscribe; do not subscribe to everything you happen to see.")
                .requiredInteger("chat_id", "Id of the channel to subscribe to")
                .mutating()
                .build(arguments -> channelMembership(arguments, true));
    }

    /** Отписка — симметрично подписке, без бана и без выхода из чата со скандалом. */
    Tool leaveChannel() {
        return Tool.named("leave_channel")
                .describedAs("Unsubscribes from a channel by chat_id: its posts stop reaching you. "
                        + "This is not a ban and not a block. Use it when the owner asks you to leave "
                        + "a channel, even if no link is at hand.")
                .requiredInteger("chat_id", "Id of the channel to leave")
                .mutating()
                .build(arguments -> channelMembership(arguments, false));
    }

    /**
     * Общее у подписки и отписки: только канал, только в круге, только по воле
     * владельца. Разрешение не привязано к открытому чату: она могла открыть
     * канал поиском, и writingChatId уже сменился бы на него — а ход всё равно
     * начал владелец.
     */
    private String channelMembership(JsonNode arguments, boolean join) {
        return channelMembership(arguments, join, telegram::chatCached, allowed);
    }

    /** Ленивые зависимости позволяют проверить гейтинг без клиента Telegram. */
    String channelMembership(JsonNode arguments, boolean join,
                             LongFunction<TdApi.Chat> chats,
                             Predicate<TdApi.Chat> circle) {
        long chatId = Numbers.longAt(arguments, "chat_id", 0);
        if (chatId == 0) {
            return "Provide the chat_id of the channel.";
        }
        TdApi.Chat chat;
        try {
            chat = chats.apply(chatId);
        } catch (RuntimeException e) {
            return "There is no chat with id " + chatId + ". Find it with search_chats first.";
        }
        if (ChatKind.of(chat) != ChatKind.CHANNEL) {
            log.info("Чат {} не канал — подписка не применяется", chatId);
            return "This is not a channel. Subscribing works for channels only; groups are left alone.";
        }
        if (!circle.test(chat)) {
            return "This channel is outside the allowed circle. Nothing changed.";
        }
        if (!leads.allows(chatId)) {
            log.info("Канал {} не по наводке владельца — подписка не применяется", chatId);
            return "Only the owner can point you at a channel to subscribe to or leave. "
                    + "Ask them first; nothing changed.";
        }
        try {
            if (join) {
                actions.joinChat(chatId);
            } else {
                actions.leaveChat(chatId);
            }
        } catch (RuntimeException e) {
            Fatal.check(e);
            log.info("Подписка на канал {} не удалась: {}", chatId, e.getMessage());
            return (join ? "Subscription" : "Unsubscription") + " failed: "
                    + ErrorNote.of(String.valueOf(e.getMessage()));
        }
        log.info(join ? "Подписалась на канал {}" : "Отписалась от канала {}", chatId);
        return join
                ? "Subscribed. New posts of this channel will reach you."
                : "Left the channel. Its posts will no longer reach you.";
    }
}
