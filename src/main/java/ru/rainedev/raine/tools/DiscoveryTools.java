package ru.rainedev.raine.tools;

import com.fasterxml.jackson.databind.JsonNode;
import it.tdlight.jni.TdApi;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.Numbers;
import ru.rainedev.raine.core.OwnerLeads;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.phone.ChatScreen;
import ru.rainedev.raine.phone.Markup;
import ru.rainedev.raine.phone.MessageFormatter;
import ru.rainedev.raine.phone.TimeAgo;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;

final class DiscoveryTools {

    private static final Logger log = LoggerFactory.getLogger(DiscoveryTools.class);

    /** Сколько чатов показывать в списке. */
    private static final int CHAT_LIST_DEPTH = 30;

    private static final int SEARCH_LIMIT = 20;

    /** Больше уже не поиск, а вываливание переписки в контекст. */
    private static final int MAX_SEARCH_LIMIT = 50;

    /** Сколько сообщений показывать вокруг найденного. */
    private static final int AROUND_DEPTH = 10;

    /** Шире окно делать нельзя: контекст затопит. */
    private static final int MAX_AROUND = 25;

    /** Столько контактов показываем разом: длиннее — простыня, а не список. */
    private static final int CONTACT_LIMIT = 50;

    /** Длиннее превью в списке чатов не нужно. */
    private static final int PREVIEW_LENGTH = 80;

    private final Telegram telegram;
    private final TelegramActions actions;
    private final ChatScreen screen;
    private final OwnerLeads leads;
    private final Predicate<TdApi.Chat> allowed;

    /** Сейчас она пишет по своему порыву, а не отвечает на уведомление. */
    private BooleanSupplier actingOnImpulse = () -> false;

    DiscoveryTools(Telegram telegram, TelegramActions actions, ChatScreen screen,
                   OwnerLeads leads, Predicate<TdApi.Chat> allowed) {
        this.telegram = telegram;
        this.actions = actions;
        this.screen = screen;
        this.leads = leads;
        this.allowed = allowed;
    }

    void actingOnImpulse(BooleanSupplier flag) {
        this.actingOnImpulse = flag;
    }

    /** Список чатов — как экран мессенджера: видно, где есть непрочитанное. */
    Tool chatList() {
        return Tool.simple("get_telegram_chats", "Shows your Telegram chats with unread counts.", arguments -> {
            // от старых к свежим: список разбирается сверху вниз, и наверху
            // должно оказаться то, до чего иначе не дойдут руки
            List<TdApi.Chat> chats = new ArrayList<>(telegram.chats(CHAT_LIST_DEPTH));
            Collections.reverse(chats);

            // чат, с которым нельзя заговорить, в списке только мешает
            chats.removeIf(chat -> !allowed.test(chat));

            if (actingOnImpulse.getAsBoolean()) {
                // весь смысл порыва — вернуться к заглохшим разговорам. Про те,
                // где есть непрочитанное, она и так узнает из уведомлений
                chats.removeIf(chat -> chat.unreadCount > 0);
            }

            StringBuilder out = new StringBuilder(
                    "You are looking at your Telegram main screen. You see these chats:\n<chats>\n");
            for (TdApi.Chat chat : chats) {
                out.append("<chat id=\"").append(chat.id).append("\" title=\"")
                        .append(Markup.attribute(chat.title))
                        .append("\" kind=\"").append(ToolHelpers.kindOf(chat)).append('"');
                if (chat.unreadCount > 0) {
                    out.append(" unread_count=\"").append(chat.unreadCount).append('"');
                }
                // по одному названию не выбрать, кому написать: превью показывает,
                // о чём там речь и как давно
                String preview = previewOf(chat);
                if (!preview.isEmpty()) {
                    out.append('>').append(preview).append("</chat>\n");
                } else {
                    out.append("/>\n");
                }
            }
            return out.append("</chats>").toString();
        });
    }

    /** Поиск человека или чата — так завязывается разговор с тем, кому ещё не писала. */
    Tool searchChats() {
        return Tool.named("search_chats")
                .describedAs("Finds a person or chat by name, @username or a t.me link. Searches your contacts, "
                        + "your existing chats and public channels at once. Use it before starting a conversation "
                        + "with someone new — if the chat already exists, continue there instead.")
                .requiredString("query", "Person's name, chat title, @username or a t.me/<username> link")
                .build(arguments -> {
                    String query = arguments.path("query").asText("").strip();
                    if (query.isEmpty()) {
                        return "Provide a name or @username to search for.";
                    }
                    Telegram.Found found = telegram.searchChats(query, SEARCH_LIMIT);
                    // наводка запоминается на весь разговор: ссылку владелец дал
                    // в первом сообщении, а «да, напиши» ответит во втором
                    found.mine().forEach(chat -> leads.vouch(chat.id));
                    found.elsewhere().forEach(chat -> leads.vouch(chat.id));
                    return foundAnswer(query, found, allowed);
                });
    }

    /**
     * Ответ поиска: наружу выходят только чаты из круга общения.
     * <p>
     * Список чатов их прячет, открытие чата проверяет круг, но поиск обходил
     * оба: название и идентификатор человека вне круга показывались тому, с кем
     * заговорить разрешено. Пустой итог отвечает той же фразой, что и вообще
     * ничего не найденный поиск — по ответу не понять, что такой чат есть.
     */
    static String foundAnswer(String query, Telegram.Found found, Predicate<TdApi.Chat> inCircle) {
        List<TdApi.Chat> mine = found.mine().stream().filter(inCircle).toList();
        List<TdApi.Chat> elsewhere = found.elsewhere().stream().filter(inCircle).toList();
        if (mine.isEmpty() && elsewhere.isEmpty()) {
            return nothingFound(query);
        }
        // разделено нарочно: со своими разговор продолжают с того места,
        // где он встал, а к чужим приходят с нуля — это разные ситуации
        StringBuilder out = new StringBuilder();
        appendChats(out, "chats_you_are_already_in", mine);
        appendChats(out, "chats_that_do_not_know_you", elsewhere);
        return out.toString();
    }

    private static void appendChats(StringBuilder out, String tag, List<TdApi.Chat> chats) {
        if (chats.isEmpty()) {
            return;
        }
        out.append('<').append(tag).append(">\n");
        for (TdApi.Chat chat : chats) {
            out.append("<chat id=\"").append(chat.id)
                    .append("\" title=\"").append(Markup.attribute(chat.title))
                    .append("\" kind=\"").append(ToolHelpers.kindOf(chat))
                    .append("\"/>\n");
        }
        out.append("</").append(tag).append(">\n");
    }

    /** Кто и что написал последним, и когда — как в списке чатов обычного клиента. */
    private String previewOf(TdApi.Chat chat) {
        if (chat.lastMessage == null) {
            return "";
        }
        long senderId = chat.lastMessage.senderId instanceof TdApi.MessageSenderUser user ? user.userId : 0;
        String preview = (telegram.nameOf(senderId) + ": "
                + MessageFormatter.contentOf(chat.lastMessage.content)).replace("\n", " ");
        if (preview.length() > PREVIEW_LENGTH) {
            preview = preview.substring(0, 30) + "..." + preview.substring(preview.length() - 30);
        }
        return Markup.body(preview) + " (" + TimeAgo.of(chat.lastMessage.date) + ")";
    }

    /** Свои контакты — список людей, которых она знает по именам. */
    Tool contactList() {
        return Tool.simple("get_contacts", "Shows people saved in your contacts.", arguments -> {
            List<TdApi.User> contacts = telegram.contacts(CONTACT_LIMIT);
            if (contacts.isEmpty()) {
                return "Your contact list is empty.";
            }
            StringBuilder out = new StringBuilder("<contacts>\n");
            for (TdApi.User user : contacts) {
                out.append("<contact user_id=\"").append(user.id).append("\" name=\"")
                        .append(Markup.attribute((user.firstName + " " + user.lastName).strip())).append("\"/>\n");
            }
            return out.append("</contacts>").toString();
        });
    }

    /**
     * Сохранение в контакты. Человек, записанный по имени, потом находится
     * поиском — иначе он теряется среди чатов, как только переписка уходит вниз.
     */
    Tool saveContact() {
        return Tool.named("save_contact")
                .describedAs("Saves a person to your contacts so you can find them by name later. Use it when "
                        + "you got to know someone and want to keep them.")
                .requiredInteger("user_id", "Id of the person")
                .requiredString("first_name", "How you want to call them in your contacts")
                .optionalString("last_name", "Optional last name")
                .mutating()
                .build(arguments -> {
                    long userId = Numbers.longAt(arguments, "user_id", 0);
                    String firstName = arguments.path("first_name").asText("").strip();
                    if (userId == 0 || firstName.isEmpty()) {
                        return "Both user_id and first_name are required.";
                    }
                    actions.saveContact(userId, firstName, arguments.path("last_name").asText("").strip());
                    log.info("Контакт сохранён: {} ({})", firstName, userId);
                    return "Contact saved.";
                });
    }

    /** Поиск по переписке — «когда мы это обсуждали?». */
    Tool searchMessages(long chatId, MessageFormatter.ChatView view) {
        return Tool.named("search_messages")
                .describedAs("Searches messages by their verbatim text, like the search in a Telegram client. "
                        + "Unlike #ask this does not use your diary — it finds an exact phrase, link or quote as "
                        + "Telegram stored it. Set everywhere to true to search across all your chats.")
                .requiredString("query", "Verbatim text (or part of it) to search for")
                .optionalString("everywhere", "Set to \"true\" to search across all your chats, not just this one.")
                .optionalString("sender_id", "Optional. Only messages from this person, by user_id.")
                .optionalString("from_days_ago", "Optional. Only messages sent at most this many days ago, "
                        + "e.g. 7 for the last week.")
                .optionalString("to_days_ago", "Optional. Only messages sent at least this many days ago, "
                        + "e.g. 1 for up until yesterday.")
                .optionalString("limit", "Optional. How many results to show. Default 20, at most 50.")
                .build(arguments -> {
                    String query = arguments.path("query").asText("").strip();
                    if (query.isEmpty()) {
                        return "Provide words to search for.";
                    }
                    boolean everywhere = "true".equalsIgnoreCase(arguments.path("everywhere").asText("false"));
                    long senderId = Numbers.longAt(arguments, "sender_id", 0);
                    long fromDaysAgo = Numbers.longAt(arguments, "from_days_ago", 0);
                    long toDaysAgo = Numbers.longAt(arguments, "to_days_ago", 0);

                    int limit = (int) Math.clamp(Numbers.longAt(arguments, "limit", SEARCH_LIMIT), 1, MAX_SEARCH_LIMIT);

                    Telegram.FoundMessages found;
                    if (everywhere) {
                        // поиск по всем чатам не должен выдавать переписку с теми,
                        // с кем ей вообще не положено общаться
                        Telegram.FoundMessages all = telegram.searchAllMessages(query, limit, fromDaysAgo, toDaysAgo);
                        found = new Telegram.FoundMessages(all.messages().stream()
                                .filter(message -> allowed.test(telegram.chatCached(message.chatId)))
                                .filter(message -> senderId == 0 || ToolHelpers.senderOf(message) == senderId)
                                .toList(), all.total());
                    } else {
                        found = telegram.searchMessages(chatId, query, senderId, limit, fromDaysAgo, toDaysAgo);
                    }
                    if (found.isEmpty()) {
                        return nothingFound(query);
                    }
                    // видно, показали ли всё или только верхушку: от этого зависит,
                    // стоит ли уточнять запрос
                    StringBuilder out = new StringBuilder("<found total_count=\"")
                            .append(found.total()).append("\" returned_count=\"")
                            .append(found.messages().size()).append("\">\n");
                    for (TdApi.Message message : found.messages()) {
                        // при поиске по всем чатам иначе непонятно, где это было сказано
                        if (everywhere) {
                            out.append("<in chat_id=\"").append(message.chatId).append("\" title=\"")
                                    .append(Markup.attribute(telegram.chatCached(message.chatId).title))
                                    .append("\">\n");
                        }
                        out.append(screen.formatter().format(message, view));
                        if (everywhere) {
                            out.append("</in>\n");
                        }
                    }
                    return out.append("</found>\n").toString();
                });
    }

    /** Контекст вокруг найденного: одна реплика без соседних часто непонятна. */
    Tool messagesAround(long chatId, MessageFormatter.ChatView view) {
        return Tool.named("view_messages_around")
                .describedAs("Shows messages before and after a given message_id, so you can see what was being "
                        + "discussed. Use it after search_messages found something but you need the context around "
                        + "it. The message itself is included and marked.")
                .requiredInteger("message_id", "Id of the message to look around")
                .optionalString("chat_id", "Optional. Chat to look in. Defaults to the chat you have open.")
                .optionalString("before", "Optional. How many older messages to include. Default 10.")
                .optionalString("after", "Optional. How many newer messages to include. Default 10.")
                .build(arguments -> {
                    long target = Numbers.longAt(arguments, "message_id", 0);
                    // поиск по всем чатам находит сообщения где угодно — смотреть
                    // вокруг них тоже надо уметь, не открывая чат целиком
                    long where = Numbers.longAt(arguments, "chat_id", chatId);
                    if (where != chatId && !allowed.test(telegram.chatCached(where))) {
                        log.info("Просмотр чата {} вне круга общения отклонён", where);
                        return "No such chat.";
                    }
                    int before = window(arguments, "before");
                    int after = window(arguments, "after");
                    List<TdApi.Message> around = telegram.messagesAround(where, target, before, after);
                    if (around.isEmpty()) {
                        return "Nothing around that message.";
                    }
                    StringBuilder out = new StringBuilder("<messages_around message_id=\"")
                            .append(target).append("\" chat_id=\"").append(where).append("\">\n");
                    for (TdApi.Message message : around) {
                        out.append(screen.formatter().format(message, view, message.id == target));
                    }
                    return out.append("</messages_around>\n").toString();
                });
    }

    /**
     * Эхо запроса, когда ничего не нашлось. Запрос сочиняет модель, но слово в
     * него она берёт из чужого сообщения: без обработки чужая скопка вернулась
     * бы в контекст уже готовым тегом — тот же класс, что #33 и #34.
     */
    static String nothingFound(String query) {
        return "Nothing found for: " + Markup.body(query);
    }

    /** Окно ограничено: слишком широкое затопит контекст и вытеснит сам разговор. */
    private static int window(JsonNode arguments, String name) {
        int value = arguments.path(name).asInt(AROUND_DEPTH);
        return Math.clamp(value, 0, MAX_AROUND);
    }
}
