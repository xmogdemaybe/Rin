package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import ru.rainedev.raine.prompt.Prompts;

/**
 * «Экран открытого чата»: то, что Raine видит, открыв переписку.
 * Шапка, сами сообщения и указания, как себя вести в чате этого типа.
 */
public final class ChatScreen {

    /**
     * С чего начинается снимок открытого чата. Общая метка: по ней пересказ
     * дневника отличает историю переписки от прочих ответов инструментов, и
     * держать её в двух местах нельзя.
     */
    public static final String SCREEN_HEAD = "You switched to the chat";

    /** Этот текст — снимок чата, а не слова собеседника. */
    public static boolean isScreen(String content) {
        return content != null && content.stripLeading().startsWith(SCREEN_HEAD);
    }

    private final MessageFormatter formatter;
    private final Prompts prompts;

    /** Приписки к сообщениям истории — подключаются снаружи. */
    private final List<HistoryNote> notes = new java.util.ArrayList<>();

    /** У скольких последних сообщений разглядывать вложения. */
    private int recentDepth = 8;

    /**
     * Что уже попало в снимок этого чата: id сообщения -> отметка последней
     * правки. Разговор живёт в контексте, и перепечатывать прочитанное в каждом
     * следующем снимке незачем: пять копий одного текста в хвосте запроса — это
     * и лишние тысячи токенов, и наведённый на фильтр Google вопрос.
     */
    private final Map<Long, Map<Long, Integer>> shown = new ConcurrentHashMap<>();

    public ChatScreen recentDepth(int depth) {
        this.recentDepth = depth;
        return this;
    }

    public MessageFormatter formatter() {
        return formatter;
    }

    public ChatScreen(MessageFormatter formatter, Prompts prompts) {
        this.formatter = formatter;
        this.prompts = prompts;
    }

    public ChatScreen note(HistoryNote note) {
        notes.add(note);
        return this;
    }

    /** Забыть, какие сообщения уже попадали в снимок: контекст пустеет вместе с ними. */
    public void forgetShown() {
        shown.clear();
    }

    /**
     * Снимок показанного — чтобы холостой порыв, открытый чат которого уйдёт из
     * истории, не оставил после себя «это она уже читала».
     */
    public Map<Long, Map<Long, Integer>> markShown() {
        Map<Long, Map<Long, Integer>> copy = new java.util.HashMap<>();
        shown.forEach((chat, seen) -> copy.put(chat, Map.copyOf(seen)));
        return copy;
    }

    public void restoreShown(Map<Long, Map<Long, Integer>> snapshot) {
        shown.clear();
        snapshot.forEach((chat, seen) -> shown.put(chat, new ConcurrentHashMap<>(seen)));
    }

    /**
     * @param text текст для модели
     * @param kind тип чата — по нему вызывающий решает, какие инструменты выдать
     */
    public record Screen(String text, ChatKind kind) {}

    /** @param messages от старых к новым — порядок чтения переписки */
    public Screen render(TdApi.Chat chat, List<TdApi.Message> messages, MessageFormatter.ChatView view) {
        ChatKind kind = ChatKind.of(chat);
        Map<Long, Integer> seen = shown.computeIfAbsent(chat.id, id -> new ConcurrentHashMap<>());

        // правка меняет текст, не меняя номера: такое сообщение читается заново
        List<TdApi.Message> fresh = messages.stream()
                .filter(message -> !seen.containsKey(message.id) || message.editDate != seen.get(message.id))
                .toList();
        if (fresh.isEmpty() && !messages.isEmpty()) {
            // новых сообщений нет, но чужое без тела она прочла бы как пустой
            // чат. Своего здесь не просит печатать ничего: оно только что стояло
            // в её же вызове
            List<TdApi.Message> theirs = messages.stream()
                    .filter(message -> !isMine(message, view))
                    .toList();
            if (!theirs.isEmpty()) {
                fresh = List.of(theirs.get(theirs.size() - 1));
            }
        }
        int skipped = messages.size() - fresh.size();
        List<SpamCollapse.Group> groups = SpamCollapse.collapse(fresh);
        List<TdApi.Message> representatives = groups.stream()
                .map(SpamCollapse.Group::representative)
                .toList();

        StringBuilder text = new StringBuilder(
                (SCREEN_HEAD + " \"%s\" in Telegram. You see last messages:\n")
                        .formatted(Markup.attribute(chat.title)));

        if (messages.isEmpty()) {
            text.append("This chat is empty! Only proceed if you looked up a @username and it led you here.\n");
        }
        if (skipped > 0) {
            text.append("(%d messages of this chat are not repeated here — you have already read them.)\n"
                    .formatted(skipped));
        }

        // вложения свежих сообщений разглядываются заранее и все сразу: по одному
        // это минута молчания, пока собеседник смотрит на непрочитанное
        int from = Math.max(0, representatives.size() - recentDepth);
        List<TdApi.Message> recent = representatives.subList(from, representatives.size());
        MediaAhead.look(formatter.media(), recent);
        // ссылки раскрываются тем же приёмом и тоже только у свежих сообщений:
        // краткая разметка старых чужие посты за собой не тянет
        formatter.links().lookAhead(recent);

        for (SpamCollapse.Group group : groups) {
            TdApi.Message message = group.representative();
            String rendered = recent.contains(message)
                    ? formatter.format(message, view, group.count())
                    : formatter.formatBriefly(message, view, group.count());
            for (HistoryNote note : notes) {
                rendered = note.addTo(chat, message, rendered);
            }
            text.append(rendered);
            List<TdApi.Message> originals = group.originals();
            for (int i = 0; i < originals.size() - 1; i++) {
                formatter.rememberCollapsed(originals.get(i));
            }
            for (TdApi.Message original : originals) {
                seen.put(original.id, original.editDate);
            }
        }

        text.append(unreadHint(representatives, view));
        text.append(instructions(chat, kind));
        return new Screen(text.toString(), kind);
    }

    /**
     * Отправленное ею самой вошло в снимок ещё до того, как Telegram показал
     * его в истории: без этой отметки следующий снимок напечатал бы те же слова
     * второй раз — третьим, если считать её собственный вызов.
     */
    public void markSent(long chatId, long messageId) {
        shown.computeIfAbsent(chatId, id -> new ConcurrentHashMap<>()).put(messageId, 0);
    }

    /** Сообщение её же, а не собеседника. */
    private static boolean isMine(TdApi.Message message, MessageFormatter.ChatView view) {
        return message.senderId instanceof TdApi.MessageSenderUser sender
                && sender.userId == view.myId();
    }

    /**
     * Когда подряд прилетело несколько сообщений, ответ «на всё сразу» часто
     * приходит невпопад: собеседник не понимает, на какую из его реплик
     * отвечаетают. Считаются только чужие сообщения ниже границы прочитанного —
     * свои собственные непрочитанными не бывают.
     */
    private String unreadHint(List<TdApi.Message> shown, MessageFormatter.ChatView view) {
        long unread = shown.stream()
                .filter(message -> !isMine(message, view))
                .filter(message -> message.id > view.lastReadInboxMessageId())
                .count();
        if (unread < 2) {
            return "";
        }
        return ("(%d messages here are still unread. One reply may cover them all; if you answer different "
                + "thoughts, point each with reply_to_message_id so it is clear what you are replying to.)\n")
                .formatted(unread);
    }

    /**
     * Название чата вставляет человек или админ — то есть это чужой текст, и
     * стоит он внутри {@code <instructions>}, который модель исполняет. Без
     * обработки заголовок «{@code </instructions>} ...» дописал бы туда
     * собственные указания.
     */
    private String instructions(TdApi.Chat chat, ChatKind kind) {
        String title = Markup.attribute(chat.title);
        return switch (kind) {
            case DM -> """

                    <instructions>
                    You are in private chat with %s (also known as direct messages or DM).

                    %s
                    </instructions>
                    """.formatted(title, prompts.load("messages_epilogue.md"));
            case GROUP -> """

                    <instructions>
                    You are in group chat called "%s".

                    %s
                    </instructions>
                    """.formatted(title, prompts.load("messages_epilogue.md"));
            case CHANNEL -> """

                    <instructions>
                    You are in a Telegram channel called "%s".
                    Read these posts for context and reflect on them. The #send_telegram_message tool is not available.
                    You can publish a new text post only through #post_to_channel if it is available. \
                    Telegram may refuse publication if this account lacks permission. This is not a conversation reply.
                    Some channels have reactions enabled. In that case, you can sometimes react with \
                    #react_with_emoji to express your feelings about a message.

                    Forwarding posts:
                    If you find a post genuinely interesting, funny, or relevant to someone you know — you can forward \
                    it to another chat using #forward_message. Be selective: only forward posts that are truly worth \
                    sharing. You can add a short comment expressing your reaction. Use #get_telegram_chats to find the \
                    destination chat_id if needed.
                    Do NOT forward ads, sponsored posts, or low-value content.
                    </instructions>
                    """.formatted(title);
        };
    }
}
