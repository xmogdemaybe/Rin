package ru.rainedev.raine.tools;

import com.fasterxml.jackson.databind.JsonNode;
import it.tdlight.jni.TdApi;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.CurrentStep;
import ru.rainedev.raine.core.ErrorNote;
import ru.rainedev.raine.core.Fatal;
import ru.rainedev.raine.core.LowQualityException;
import ru.rainedev.raine.core.Numbers;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.phone.ChatScreen;
import ru.rainedev.raine.telegram.Lockdown;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;

final class MessageTools {

    private static final Logger log = LoggerFactory.getLogger(MessageTools.class);

    /** Длиннее — уже не разговорное сообщение, а простыня. */
    private static final int MAX_MESSAGE_LENGTH = 700;

    /** Столько сообщений подряд — уже не разговор, а поток. */
    private static final int MAX_IN_A_ROW = 10;

    /**
     * Столько идентификаторов принимаем за один вызов. Правка и удаление
     * обратимы лишь частично, а список на сотню номеров — это зачистка
     * переписки, до которой легко дойти одной фразой постороннего.
     */
    private static final int MAX_IDS_IN_ONE_GO = 10;

    /** Насколько настойчиво просить разбивать длинные реплики. */
    private static final double SPLIT_NUDGE = 0.3;

    /** Вероятность одной опечатки на сообщение. */
    private static final double TYPO_PROBABILITY = 0.02;

    /** Насколько часто она сама замечает свою опечатку. */
    private static final double TYPO_NOTICED = 0.7;

    private final Telegram telegram;
    private final TelegramActions actions;
    private final ChatScreen screen;
    private final Lockdown lockdown;
    private final AntiRepeat antiRepeat;
    private final TypingRhythm rhythm;
    private final RandomGenerator random;
    private final Supplier<Config.Behaviour> behaviour;
    private final LongSupplier writingChatId;
    private final Supplier<Path> gallery;
    private final Supplier<Path> voiceDir;
    private final BooleanSupplier hasCamera;
    private final BooleanSupplier hasVoice;

    /** Счётчик текстовых лиц: свои для каждого чата. */
    private final Kaomoji kaomoji = new Kaomoji();

    MessageTools(Telegram telegram, TelegramActions actions, ChatScreen screen,
                 Lockdown lockdown, AntiRepeat antiRepeat, TypingRhythm rhythm,
                 RandomGenerator random, Supplier<Config.Behaviour> behaviour,
                 LongSupplier writingChatId, Supplier<Path> gallery, Supplier<Path> voiceDir,
                 BooleanSupplier hasCamera, BooleanSupplier hasVoice) {
        this.telegram = telegram;
        this.actions = actions;
        this.screen = screen;
        this.lockdown = lockdown;
        this.antiRepeat = antiRepeat;
        this.rhythm = rhythm;
        this.random = random;
        this.behaviour = behaviour;
        this.writingChatId = writingChatId;
        this.gallery = gallery;
        this.voiceDir = voiceDir;
        this.hasCamera = hasCamera;
        this.hasVoice = hasVoice;
    }

    /**
     * Отправка сообщения. Живой разговор состоит из коротких реплик,
     * поэтому простыня отклоняется с просьбой разбить её на части.
     * <p>
     * Цитирование по умолчанию не ставится: в переписке отвечают обычным
     * сообщением, а цитата нужна, только когда разговор ушёл вперёд и надо
     * показать, к чему относится реплика.
     */
    Tool send(long chatId) {
        // счётчик живёт вместе с открытым чатом: в новом разговоре счёт заново
        int[] inARow = {0};
        long[] lastQuoted = {0};
        return Tool.named("send_telegram_message")
                .describedAs("Sends one short message to the currently opened chat. "
                        + "One call = one message. Split longer thoughts into several calls.")
                .optionalString("text", "Text of the message. May be left out if you attach a photo or a voice "
                        + "message.")
                .optionalString("allow_typos", "Optional. Set to \"false\" for a message where a typo would be "
                        + "out of place. Defaults to true.")
                .optionalString("photo_filename", "Optional. Filename returned by take_photo — the photo will be "
                        + "sent with this text as its caption.")
                .optionalString("audio_filename", "Optional. Filename returned by record_audio — the voice message "
                        + "will be sent instead of text.")
                .optionalString("reply_to_message_id",
                        "Optional. Quote a specific earlier message by its message_id. Leave empty for a normal "
                                + "reply — quoting every message looks unnatural in a live conversation.")
                .mutating()
                .buildOutcome(arguments -> {
                    String text = arguments.path("text").asText("").replace("\r", "").strip();
                    String photoName = arguments.path("photo_filename").asText("").strip();
                    String audioName = arguments.path("audio_filename").asText("").strip();

                    // «печатает…» держится всё время работы инструмента: пока считается
                    // вектор и грузится файл, собеседник иначе видит пустоту
                    try (TypingIndicator ignored = TypingIndicator.typing(actions, chatId)) {

                    if (text.isEmpty() && photoName.isEmpty() && audioName.isEmpty()) {
                        throw new LowQualityException("Пустое сообщение отправлять незачем — напиши, что хотела.");
                    }
                    if (!photoName.isEmpty() && !audioName.isEmpty()) {
                        return Tool.Outcome.text("You cannot attach a photo and a voice message at once.");
                    }
                    if (!audioName.isEmpty() && !text.isEmpty()) {
                        // у голосового не бывает подписи: либо голос, либо текст
                        return Tool.Outcome.text("A voice message cannot carry text. Send them separately.");
                    }
                    if (inARow[0] > MAX_IN_A_ROW) {
                        // предупреждения она перестаёт замечать — дальше только отказ
                        return Tool.Outcome.text("Too many messages in a row. Stop and let them answer.");
                    }
                    if (text.length() > MAX_MESSAGE_LENGTH) {
                        throw new LowQualityException(
                                "Слишком длинно для переписки (%d символов). Разбей на несколько коротких сообщений."
                                        .formatted(text.length()));
                    }
                    // чем длиннее реплика, тем выше шанс попросить разбить её на части.
                    // мягкий отказ работает лучше жёсткого предела: короткие сообщения
                    // становятся привычкой, а не исключением
                    // придираемся, только если это единственная отправка за шаг:
                    // когда она и так шлёт несколько реплик подряд, придирка ни к чему
                    if (!text.contains("```")
                            && CurrentStep.countOf("send_telegram_message") <= 1
                            && random.nextDouble() < Math.clamp((text.length() - 50) / 200.0, 0, 1) * SPLIT_NUDGE) {
                        throw new LowQualityException("""
                                Разбей ответ на короткие отдельные сообщения. Например:
                                - ахахаха
                                - ты смешной
                                - научишь так же?""");
                    }
                    Long quotedCheck = quotedMessageId(arguments);
                    if (quotedCheck != null && quotedCheck == lastQuoted[0]) {
                        // на одно и то же сообщение дважды подряд не отвечают
                        quotedCheck = null;
                    } else if (quotedCheck != null) {
                        lastQuoted[0] = quotedCheck;
                    }
                    if (quotedCheck != null && telegram.message(chatId, quotedCheck).isEmpty()) {
                        // сообщение из другого чата: модель путает чаты, а цитата
                        // из чужой переписки — это уже утечка личного
                        log.warn("Попытка процитировать сообщение {} не из этого чата", quotedCheck);
                        return Tool.Outcome.text("That message is not from this chat. Quote only messages you see here, "
                                + "or leave reply_to_message_id empty.");
                    }

                    // снимок уходит с первой строкой в подписи, остальные строки —
                    // отдельными сообщениями следом, как обычная реплика
                    if (!photoName.isEmpty()) {
                        if (!ToolHelpers.isPlainFilename(photoName)) {
                            return Tool.Outcome.text("Filename must be a plain name: no path, no drive letter.");
                        }
                        Path photo = ToolHelpers.fileInside(gallery.get(), photoName);
                        if (photo == null) {
                            return Tool.Outcome.text("There is no such photo. Take one with take_photo first.");
                        }
                        // подпись к снимку — то же сообщение, что и обычный текст:
                        // лица считаются и на ней
                        List<String> pieces = piecesToSend(chatId, text);
                        long sent;
                        try (TypingIndicator uploading = TypingIndicator.uploadingPhoto(actions, chatId)) {
                            sent = confirmDelivery(actions.sendPhoto(chatId, photo,
                                    pieces.isEmpty() ? "" : pieces.getFirst()));
                        }
                        if (sent == 0) {
                            return Tool.Outcome.text("The photo could not be sent. Something is wrong with the connection "
                                    + "or the account.");
                        }
                        if (screen != null) {
                            screen.markSent(chatId, sent);
                        }
                        log.info("Фото отправлено в чат {}: {}", chatId, photoName);
                        for (String rest : pieces.subList(Math.min(1, pieces.size()), pieces.size())) {
                            try {
                                rhythm.sleepBefore(rest.length(), () -> actions.typing(chatId));
                                long restSent = confirmDelivery(actions.sendMessage(chatId, rest, null));
                                if (restSent == 0) {
                                    inARow[0]++;
                                    return Tool.Outcome.delivered(
                                            "Photo sent, but the follow-up text could not be delivered.");
                                }
                                if (screen != null) {
                                    screen.markSent(chatId, restSent);
                                }
                            } catch (RuntimeException e) {
                                Fatal.check(e);
                                log.warn("Не удалось доотправить подпись после фото в чат {}: {}", chatId, e.toString());
                                inARow[0]++;
                                return Tool.Outcome.delivered(
                                        "Photo sent, but the follow-up text could not be delivered.");
                            }
                        }
                        inARow[0]++;
                        return Tool.Outcome.delivered("Photo sent.");
                    }

                    if (!audioName.isEmpty()) {
                        if (!ToolHelpers.isPlainFilename(audioName)) {
                            return Tool.Outcome.text("Filename must be a plain name: no path, no drive letter.");
                        }
                        Path recorded = ToolHelpers.fileInside(voiceDir.get(), audioName);
                        if (recorded == null) {
                            return Tool.Outcome.text(
                                    "There is no such voice message. Record one with record_audio first.");
                        }
                        long sent;
                        try (TypingIndicator recording = TypingIndicator.recordingVoice(actions, chatId)) {
                            sent = confirmDelivery(actions.sendVoice(chatId, recorded, ToolHelpers.secondsOf(recorded)));
                        }
                        if (sent == 0) {
                            return Tool.Outcome.text(
                                    "The voice message could not be sent. Something is wrong with the connection "
                                            + "or the account.");
                        }
                        if (screen != null) {
                            screen.markSent(chatId, sent);
                        }
                        log.info("Голосовое отправлено в чат {}: {}", chatId, audioName);
                        return Tool.Outcome.delivered("Voice message sent.");
                    }

                    antiRepeat.check(chatId, text);

                    boolean allowTypos = !"false".equalsIgnoreCase(arguments.path("allow_typos").asText("true"));
                    Long quoted = quotedCheck;

                    long lastSent = 0;

                    // переносы строк внутри одной реплики — это отдельные сообщения
                    List<String> pieces = piecesToSend(chatId, text);
                    if (pieces.isEmpty()) {
                        // лица срезаны, а слов за ними не было
                        return Tool.Outcome.text(
                                "Nothing was sent — without the text faces this message had no words left.");
                    }
                    boolean anySent = false;
                    for (String piece : pieces) {
                        Typos.Slip slip = allowTypos
                                ? Typos.maybeAdd(piece, TYPO_PROBABILITY, random)
                                : new Typos.Slip(piece, "");

                        long sent;
                        try {
                            actions.typing(chatId);
                            rhythm.sleepBefore(slip.text().length(), () -> actions.typing(chatId));
                            // номер, который отдаётся модели, — настоящий: по временному
                            // не поправить и не удалить только что отправленное
                            long temporary = actions.sendMessage(chatId, slip.text(), quoted);
                            sent = confirmDelivery(temporary);
                        } catch (RuntimeException e) {
                            Fatal.check(e);
                            if (anySent) {
                                log.warn("Не удалось доотправить часть сообщения в чат {}: {}", chatId, e.toString());
                                inARow[0]++;
                                return Tool.Outcome.delivered(
                                        "Part of the message was sent, but the rest could not be delivered.");
                            }
                            throw e;
                        }
                        if (sent == 0) {
                            if (anySent) {
                                inARow[0]++;
                                return Tool.Outcome.delivered(
                                        "Part of the message was sent, but the rest could not be delivered.");
                            }
                            return Tool.Outcome.text("The message could not be sent. Something is wrong with the connection "
                                    + "or the account.");
                        }
                        anySent = true;
                        quoted = null;   // цитата уместна только у первого сообщения
                        lastSent = sent;
                        log.info("Отправлено в чат {}: {}", chatId, slip.text());
                        if (screen != null) {
                            // отправленное считается показанным: без этого следующий
                            // снимок чата напечатал бы её же слова третьим копированием
                            screen.markSent(chatId, sent);
                        }

                        if (slip.happened()) {
                            try {
                                fixTypo(chatId, sent, piece);
                            } catch (RuntimeException e) {
                                Fatal.check(e);
                                log.warn("Не удалось исправить опечатку в чате {}: {}", chatId, e.toString());
                            }
                        }
                    }
                    // считаем вызовы, а не строки: реплика, разбитая на три части,
                    // остаётся одной репликой
                    inARow[0]++;
                    return Tool.Outcome.delivered(textSendResult(inARow[0], lastSent));
                    }
                });
    }

    /**
     * Строки реплики — каждая своим сообщением, текстовые лица по счётчику
     * чата. Лицо — не подпись к каждому сообщению, а исключение: раз в N реплик.
     * <p>
     * Пустого куска не вернёт: от строки, состоявшей из одного лица, после
     * срезки не остаётся ничего, а пустое сообщение не отправить.
     */
    List<String> piecesToSend(long chatId, String text) {
        return linesOf(text).stream()
                // знак препинания не подменяем: длинное тире — это её текст, а
                // не оплошность, и вычищать его здесь никто не просил
                .map(line -> kaomoji.gate(chatId, line, behaviour.get().kaomojiEvery()))
                .filter(piece -> !piece.isEmpty())
                .toList();
    }

    /** Пустые строки внутри реплики отправлять незачем. */
    private static List<String> linesOf(String text) {
        return Arrays.stream(text.split("\n"))
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .toList();
    }

    /** Реакция — способ откликнуться, не заводя разговор. */
    Tool react(long chatId) {
        return react(chatId, messageId -> telegram.message(chatId, messageId));
    }

    /**
     * @param target как достать сообщение: в проверках подставляется без клиента
     *               Telegram, в работе это обычный запрос к нему
     */
    Tool react(long chatId, LongFunction<Optional<TdApi.Message>> target) {
        return Tool.named("react_with_emoji")
                .describedAs("Reacts to a message with an emoji. A subtle way to acknowledge something without "
                        + "sending a full reply. Allowed: " + String.join(" ", Emoji.ALLOWED))
                .requiredInteger("message_id", "Id of the message to react to")
                .requiredString("emoji", "One emoji from the allowed list (note: 😛, 😜, and 😝 are not "
                        + "supported by Telegram reactions; use 🤪 or 😁 instead)")
                .mutating()
                .build(arguments -> {
                    long messageId = Numbers.longAt(arguments, "message_id", 0);
                    String wanted = Emoji.normalize(arguments.path("emoji").asText(""));
                    if (wanted.isEmpty()) {
                        log.info("Реакция не поставлена: эмодзи не разобрано ({})",
                                arguments.path("emoji").asText(""));
                        return "Provide an emoji to react with.";
                    }

                    // сначала — есть ли вообще такое сообщение. Промах по номеру
                    // выглядел как «здесь нельзя реагировать», она делала вывод,
                    // что реакции сломаны, и неделями сообщала об этом как о баге
                    TdApi.Message found = target.apply(messageId).orElse(null);
                    if (found == null) {
                        log.info("Реакция не поставлена: сообщения {} нет в чате {}", messageId, chatId);
                        return "There is no message with id " + messageId + " in this chat. Look at the "
                                + "message_id values you actually see here and pick one of those.";
                    }

                    // снимок чата берётся на шаге открытия, а сообщение человека
                    // может прийти секундой позже — и самым свежим на экране
                    // останется её же реплика, на которую она и ставит сердечко
                    String selfLike = ownMessageRefusal(found);
                    if (!selfLike.isEmpty()) {
                        log.info("Реакция на своё сообщение {} — отказ", messageId);
                        return selfLike;
                    }

                    // берём ту форму эмодзи, которую называет сам Telegram: у одних
                    // реакций есть невидимый вариационный селектор, у других нет,
                    // и набор отличается от чата к чату
                    List<String> available = telegram.availableReactions(chatId, messageId);
                    String exact = available.stream()
                            .filter(candidate -> Emoji.normalize(candidate).equals(wanted))
                            .findFirst()
                            .orElse(null);

                    // пустой список — не запрет: Telegram отдаёт набор не всегда
                    // и не сразу, а в личной переписке реакции есть всегда.
                    // Раньше на это отвечали отказом, и «реакции не работают»
                    // тянулось неделями
                    if (exact == null && available.isEmpty()) {
                        log.info("Набор реакций для сообщения {} пуст — пробую поставить {} как есть",
                                messageId, wanted);
                        exact = wanted;
                    }
                    if (exact == null) {
                        // без этой строки «реакции иногда не работают» не расследовать:
                        // отказ уходит модели, а в журнале не остаётся ничего
                        log.info("Реакция {} недоступна для сообщения {}; здесь можно: {}",
                                wanted, messageId, String.join(" ", available));
                        return "The reaction " + wanted + " isn't available for this message. Allowed here: "
                                + String.join(" ", available) + ". Pick one of those, or just skip reacting.";
                    }

                    try {
                        actions.react(chatId, messageId, exact);
                    } catch (RuntimeException e) {
                        // отдельные сообщения не принимают реакции по своим причинам.
                        // Важно, чтобы она не решила, что инструмент сломан вообще
                        log.info("Реакция на сообщение {} не прошла: {}", messageId, e.getMessage());
                        String reason = e.getMessage() == null ? "" : e.getMessage().toUpperCase();
                        if (reason.contains("REACTION")) {
                            // здесь их и правда нельзя — но узнали мы это только сейчас
                            return "Reactions are switched off in this chat, so nobody can react here. "
                                    + "Nothing is broken: just skip reacting and carry on.";
                        }
                        return "This particular message did not accept the reaction. Happens with some "
                                + "messages; nothing is broken. Skip it and carry on.";
                    }
                    log.info("Реакция {} на сообщение {}", exact, messageId);
                    return "Reaction " + exact + " added.";
                });
    }

    /** Пересылка — поделиться чужим постом, не пересказывая его. */
    Tool forward(long fromChatId) {
        return forward(fromChatId, chatId -> telegram.chatCached(chatId), userId -> telegram.isContact(userId),
                (chatId, messageId) -> telegram.message(chatId, messageId).isPresent());
    }

    /** Ленивые зависимости позволяют проверить обработчик без клиента Telegram. */
    Tool forward(long fromChatId, LongFunction<TdApi.Chat> chats,
                 LongPredicate contacts,
                 BiPredicate<Long, Long> messageExists) {
        return Tool.named("forward_message")
                .describedAs("Forwards a message from this chat to another one — to a friend, a group, or to your "
                        + "saved messages. Use it when you find something worth sharing. You can add a comment; "
                        + "it goes as a separate message after the forward, the way people do it. Telegram may "
                        + "refuse some or all of them: the answer says how many went through, and those must not "
                        + "be forwarded again.")
                .requiredString("message_id", "Id of the message to forward, or several ids separated by commas")
                .requiredInteger("to_chat_id", "Id of the destination chat. Use your own chat id to save it "
                        + "for yourself.")
                .optionalString("comment", "Optional. Your reaction, sent right after the forwarded message.")
                .mutating()
                .build(arguments -> {
                    // набор сохраняет тулзу прошлого чата: пересылать из чата,
                    // который уже не открыт, значит брать его id по памяти
                    if (writingChatId.getAsLong() != fromChatId) {
                        return "Open this chat before forwarding from it. Nothing was forwarded.";
                    }
                    long toChatId = Numbers.longAt(arguments, "to_chat_id", 0);
                    List<Long> ids = Numbers.idsAt(arguments, "message_id");
                    if (ids.isEmpty()) {
                        return "Provide the id of the message to forward.";
                    }
                    if (tooMany(ids)) {
                        // поделиться постом и вывалить чат целиком — разные поступки,
                        // и границы между ними в этом инструменте не было
                        return "That is too much to share at once. Forward up "
                                + MAX_IDS_IN_ONE_GO + " messages, and say what they are about.";
                    }
                    try {
                        // круг общения проверяется с обеих сторон: инструмент доживает
                        // до конца хода, а сужает круг владелец на ходу
                        if (!ToolHelpers.allowed(chats.apply(fromChatId), lockdown, contacts)) {
                            log.info("Пересылка из чата {} вне круга общения отклонена", fromChatId);
                            return "This chat is outside your circle — you cannot take messages from it. "
                                    + "Nothing was forwarded.";
                        }
                        // получатель тоже должен быть в круге общения: иначе переписку
                        // можно переслать кому угодно в обход ограничения
                        if (!ToolHelpers.allowed(chats.apply(toChatId), lockdown, contacts)) {
                            log.info("Пересылка в чат {} вне круга общения отклонена", toChatId);
                            return "You cannot forward anything to that chat.";
                        }
                        // проверяем до отправки: переслать половину и упасть хуже,
                        // чем не пересылать вовсе
                        for (long id : ids) {
                            if (!messageExists.test(fromChatId, id)) {
                                return "Message " + id + " is not in this chat.";
                            }
                        }
                    } catch (RuntimeException e) {
                        Fatal.check(e);
                        return forwardingError(toChatId, "The forward was not sent: Telegram did not answer "
                                + "while it was being checked. Nothing was forwarded.", e.getMessage());
                    }

                    int asked = ids.size();
                    int forwarded;
                    try {
                        forwarded = actions.forward(toChatId, fromChatId,
                                ids.stream().mapToLong(Long::longValue).toArray());
                    } catch (RuntimeException e) {
                        Fatal.check(e);
                        // отказ и таймаут приходят одним интерфейсом: ни тот, ни другой
                        // не доказывает, что Telegram ничего не переслал
                        return forwardingError(toChatId, "Telegram refused the forward or did not answer in time. "
                                + "Check the destination chat; do not forward these messages again blindly.",
                                e.getMessage());
                    }
                    if (forwarded == 0) {
                        return forwardingError(toChatId, "Telegram forwarded none of the " + asked
                                + " message(s) and gave no reason. Nothing was sent, and no comment was added.", null);
                    }
                    if (forwarded < asked) {
                        // половина связки — не успех: повторить «остальное» вслепую
                        // значит продублировать то, что уже дошло
                        return forwardingError(toChatId, "Telegram forwarded " + forwarded + " of " + asked
                                + " messages and refused the rest. What went through is already there — "
                                + "do not forward again. No comment was added.", null);
                    }
                    log.info("Переслано сообщений: {} в чат {}", forwarded, toChatId);

                    String comment = arguments.path("comment").asText("").strip();
                    if (comment.isEmpty()) {
                        return asked == 1 ? "Message forwarded." : "Forwarded " + forwarded + " messages.";
                    }
                    try {
                        rhythm.sleepBefore(comment.length(), () -> actions.typing(toChatId));
                        long commentId = actions.sendMessage(toChatId, comment, null);
                        if (commentId == 0) {
                            return forwardingError(toChatId, wentThrough(forwarded) + "but the comment was not sent. "
                                            + "Do not forward again; say it as a plain message if you still want to.",
                                    "Telegram returned no message id.");
                        }
                        noteSent(toChatId, commentId);
                        log.info("Комментарий к пересылке: {}", comment);
                    } catch (RuntimeException e) {
                        Fatal.check(e);
                        // пересылка уже принята: чинить надо только комментарий,
                        // а повторный вызов удвоит чужой пост у получателя
                        return forwardingError(toChatId, wentThrough(forwarded) + "but the comment was not sent. "
                                + "Do not forward again — the messages are already there.", e.getMessage());
                    }
                    return wentThrough(forwarded) + "your comment went right after it.";
                });
    }

    private static String wentThrough(int count) {
        return count == 1 ? "Message forwarded, " : "Forwarded " + count + " messages, ";
    }

    /** Чужой ответ Telegram в журнал и в контекст идёт только короткой выжимкой. */
    private static String forwardingError(long chatId, String status, String reason) {
        String note = ErrorNote.of(reason);
        log.warn("Пересылка в чат {}: {}{}", chatId, status, note.isEmpty() ? "" : " " + note);
        return note.isEmpty() ? status : status + " " + note;
    }

    /** Правка уже отправленного — вместо второго сообщения «*опечатка». */
    Tool editMessage(long chatId) {
        return Tool.named("edit_message_text")
                .describedAs("Edits the text of your own message you have already sent. Use this to fix a typo "
                        + "or correct a mistake you notice in your own message.")
                .requiredInteger("message_id", "Id of your message")
                .requiredString("text", "New text")
                .mutating()
                .build(arguments -> {
                    long messageId = Numbers.longAt(arguments, "message_id", 0);
                    String text = arguments.path("text").asText("").strip();
                    if (text.isEmpty()) {
                        return "New text must not be empty.";
                    }
                    // сверяемся с Telegram: у него свой идентификатор, и правка
                    // по выдуманному номеру молча уходила бы в никуда
                    Optional<TdApi.Message> existing = telegram.message(chatId, messageId);
                    if (existing.isEmpty()) {
                        return "There is no such message in this chat. Check the message_id.";
                    }
                    // правка чужого сообщения — не «*опечатка», а подмена чужих
                    // слов; Telegram обычно отказывает, но отказ должен объяснять
                    if (!isHers(existing.get(), telegram.myId())) {
                        return "That message is not yours. You can only edit what you sent.";
                    }
                    long realId = existing.get().id;
                    // у подписи к снимку правится не текст, а именно подпись
                    boolean isMedia = !(existing.get().content instanceof TdApi.MessageText);
                    actions.editText(chatId, realId, text, isMedia);
                    telegram.forgetMessage(chatId, realId);   // текст сменился
                    log.info("Сообщение {} изменено", realId);
                    return "Message edited.";
                });
    }

    /** Удаление своего сообщения — передумала. */
    Tool deleteMessage(long chatId) {
        return Tool.named("remove_message")
                .describedAs("Deletes your own message for everyone. Use it when you sent something to the wrong "
                        + "chat or want to take it back.")
                .requiredString("message_id", "Id of your message, or several ids separated by commas")
                .mutating()
                .build(arguments -> {
                    // модель порой хочет убрать сразу несколько своих реплик
                    List<Long> ids = Numbers.idsAt(arguments, "message_id");
                    if (ids.isEmpty()) {
                        return "Provide the id of the message to delete.";
                    }
                    if (tooMany(ids)) {
                        return "That is a wall of messages, not a take-back. Remove up "
                                + MAX_IDS_IN_ONE_GO + " at a time.";
                    }
                    // проверяем до удаления: сообщения из другого чата удалять нечем,
                    // а промах по номеру иначе выглядел бы как успех
                    for (long id : ids) {
                        Optional<TdApi.Message> found = telegram.message(chatId, id);
                        if (found.isEmpty()) {
                            return "Message " + id + " is not in this chat.";
                        }
                        // «своё» обещано в описании инструмента: в группе с правами
                        // администратора чужие сообщения тоже удаляются, и одного
                        // намёка постороннего хватило бы стереть всё вокруг неё
                        if (!isHers(found.get(), telegram.myId())) {
                            return "Message " + id + " is not yours. You can only remove what you sent.";
                        }
                    }
                    ids.forEach(id -> {
                        actions.deleteMessage(chatId, id);
                        telegram.forgetMessage(chatId, id);
                    });
                    log.info("Удалено сообщений: {}", ids.size());
                    return "Deleted " + ids.size() + " message(s).";
                });
    }

    /**
     * Её ли это сообщение. Править и удалять можно только своё — в групповом
     * чате с правами администратора Telegram позволяет и чужое, поэтому тут
     * полагаться на отказ сервера нельзя.
     */
    static boolean isHers(TdApi.Message message, long myId) {
        // ноль — это служебное сообщение без автора; подставлять под неё его нельзя
        return myId != 0 && ToolHelpers.senderOf(message) == myId;
    }

    /**
     * Её ли это сообщение — но для реакции, где отвечать надо чужому. Здесь
     * довольно признак {@code isOutgoing}: автор сравнивать не с кем, своего
     * идентификатора у проверки нет да и не нужен он.
     *
     * @return пустая строка, если реагировать можно
     */
    static String ownMessageRefusal(TdApi.Message message) {
        return message.isOutgoing
                ? "That is your own message. React to what the other person said, or just say it in a reply."
                : "";
    }

    /** Потолок на идентификаторы в одном вызове — общий для пересылки, правки и удаления. */
    static boolean tooMany(List<Long> ids) {
        return ids.size() > MAX_IDS_IN_ONE_GO;
    }

    /**
     * Человек замечает свою опечатку и тихо правит сообщение. Досыл «*слово»
     * следом — уже другая привычка, и вторая реплика в чате только мешает.
     */
    private void fixTypo(long chatId, long sentMessageId, String correct) {
        fixTypo(chatId, sentMessageId, correct, random, delay -> {
            try {
                Thread.sleep(delay);
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        });
    }

    /** Та же правка с явным случаем и паузой: так её проверяют без сна. */
    void fixTypo(long chatId, long sentMessageId, String correct,
                 RandomGenerator random, LongPredicate pause) {
        // иногда опечатка так и остаётся незамеченной — это тоже по-человечески
        if (random.nextDouble() >= TYPO_NOTICED) {
            return;
        }
        if (!pause.test(1500L + random.nextInt(3500))) {
            return;
        }
        actions.editText(chatId, sentMessageId, correct, false);
        log.info("Опечатка исправлена правкой сообщения");
    }

    /**
     * Чем заканчивается удачная отправка текста: настоящий результат тулзы и,
     * изредка, совет кода рядом с ним. Откатом это не становится никогда —
     * реплика уже в чате, а выкинутый из контекста совет цикл клал бы репликой
     * собеседника, и она отвечала на него вслух живому человеку.
     */
    String textSendResult(int inARow, long messageId) {
        return sendResult(inARow, messageId) + livelinessNote();
    }

    private long confirmDelivery(long temporary) {
        if (temporary == 0) {
            return 0L;
        }
        if (telegram == null) {
            return temporary;
        }
        return telegram.confirmedId(temporary);
    }

    /**
     * Отправленное считается показанным: без отметки следующий снимок чата
     * напечатал бы её же вложение второй раз. Номер берётся из подтверждения
     * Telegram — тот самый, что придёт потом в истории. Ждать подтверждения
     * незачем, если отмечать некуда.
     */
    private void noteSent(long chatId, long temporary) {
        if (screen == null || temporary == 0) {
            return;
        }
        long sent = telegram.confirmedId(temporary);
        if (sent != 0) {
            screen.markSent(chatId, sent);
        }
    }

    /**
     * Ответ на отправку. Идентификатор нужен, чтобы она могла поправить своё же
     * сообщение — без него исправить опечатку нечем. Само слово здесь не
     * повторяется: оно только что стояло в её же вызове, а третья копия
     * раздувает запрос и подсовывает фильтру то, что она уже сказала.
     */
    private static String sendResult(int inARow, long messageId) {
        String result = "Message sent; message_id=%d.".formatted(messageId);
        if (inARow > 5) {
            // заговорить человека — обычная беда: сообщения идут одно за другим,
            // а ответить он не успевает
            return result + "\n\nWarning: you have sent " + inARow
                    + " messages in a row! Give your participant space to breathe!";
        }
        if (inARow < 3) {
            // чем закончить ход — нейтральная строчка, а не приглашение писать
            // ещё: второе сообщение «на всякий случай» как раз и вылезало хвостом
            return result + "\n\nCall #wait if nothing else is needed.";
        }
        return result;
    }

    /**
     * Строка, дописываемая к результату отправки. Редко и только когда есть из
     * чего выбирать: при одном доступном способе «разнообразие» превращается в
     * навязчивый стикер, а на пустом списке тут и вовсе падал `nextInt(0)`.
     */
    static String livelinessAdvice(List<String> options, double chance, RandomGenerator random) {
        if (options.size() < 2 || random.nextDouble() >= chance) {
            return "";
        }
        return "\n\nThis is the code's note, not a request from your participant: a chat doesn't have to be "
                + "one wall of text. You could " + options.get(random.nextInt(options.size()))
                + " — but only when it fits, and silence about it is fine too.";
    }

    /** Чем можно оживить переписку прямо сейчас. */
    private List<String> livelinessOptions() {
        List<String> options = new ArrayList<>();
        if (behaviour.get().stickers()) {
            options.add("send a sticker (#sticker_send)");
        }
        if (hasCamera.getAsBoolean()) {
            options.add("take a photo (#take_photo) or send an old one from the gallery");
        }
        if (hasVoice.getAsBoolean()) {
            options.add("record a voice message (#record_audio)");
        }
        return options;
    }

    /**
     * Изредка напоминает, что переписка не обязана состоять из одного текста.
     * <p>
     * Раньше это был откат: брошенное {@code LowQualityException} сообщение
     * выкидывалось из контекста, а текст напоминания цикл клал рядом как реплику
     * собеседника — и она отвечала на него вслух живому человеку («да не хочу я
     * стикеры отправлять»), теряя собственное сообщение. Теперь это строчка
     * результата тулзы: отправленное остаётся отправленным.
     */
    private String livelinessNote() {
        List<String> options = livelinessOptions();
        String advice = livelinessAdvice(options, behaviour.get().toolReminder(), random);
        if (!advice.isEmpty()) {
            log.info("Напоминаю разнообразить общение: {}", advice.strip());
        }
        return advice;
    }

    /** Модель может прислать id строкой, числом или не прислать вовсе. */
    private static Long quotedMessageId(JsonNode arguments) {
        return Numbers.longAt(arguments, "reply_to_message_id").orElse(null);
    }
}
