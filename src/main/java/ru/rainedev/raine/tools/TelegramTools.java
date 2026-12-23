package ru.rainedev.raine.tools;

import com.fasterxml.jackson.databind.JsonNode;
import it.tdlight.jni.TdApi;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.LongUnaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.CurrentStep;
import ru.rainedev.raine.core.LowQualityException;
import ru.rainedev.raine.core.Numbers;
import ru.rainedev.raine.core.OwnerLeads;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.image.ImageGenerator;
import ru.rainedev.raine.memory.Diary;
import ru.rainedev.raine.memory.TraitSignal;
import ru.rainedev.raine.memory.TraitSignals;
import ru.rainedev.raine.phone.ChatKind;
import ru.rainedev.raine.phone.ChatScreen;
import ru.rainedev.raine.phone.Markup;
import ru.rainedev.raine.phone.MessageFormatter;
import ru.rainedev.raine.speech.VoiceGenerator;
import ru.rainedev.raine.telegram.Lockdown;
import ru.rainedev.raine.telegram.Stories;
import ru.rainedev.raine.telegram.StoryAudience;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;
import ru.rainedev.raine.vision.TelegramMedia;

/** Инструменты для работы с Telegram. Состав зависит от того, где Raine сейчас находится. */
public final class TelegramTools {

    private static final Logger log = LoggerFactory.getLogger(TelegramTools.class);

    /** Больше этого числа сообщений при открытии чата не подгружается никогда. */
    private static final int HISTORY_DEPTH = 30;

    static final int STORY_FEED_LIMIT = StoryTools.STORY_FEED_LIMIT;
    static final int STORY_AUTO_WATCH = StoryTools.STORY_AUTO_WATCH;
    static final String STORY_GONE = StoryTools.STORY_GONE;

    /**
     * Заметка о себе уходит в метаданные дневника, а ночью — в промпт роста
     * одной строкой: без разметки и без простыни в ней смысла нет.
     */
    private static final int TRAIT_KIND_LIMIT = 40;
    private static final int TRAIT_LIMIT = 160;
    private static final int TRAIT_SUBJECT_LIMIT = 40;

    /** Насколько часто напоминать, что можно не только писать текстом. */
    private static final double LIVELIER_REMINDER = 0.02;

    /** Как часто текстовое лицо уместно, пока настройки не прочитаны. */
    private static final int KAOMOJI_EVERY = 4;

    /** Сообщает, чем закончилась фоновая съёмка. */
    @FunctionalInterface
    public interface PhotoOutcome {
        void report(long chatId, boolean ready, String message);
    }

    private final Telegram telegram;
    private final TelegramActions actions;
    private final ChatScreen screen;
    private final Lockdown lockdown;
    private final AntiRepeat antiRepeat;
    private final StickerTools stickers;
    private TelegramMedia media;
    private final TypingRhythm rhythm;
    private final RandomGenerator random = new Random();
    private volatile long writingChatId;

    /**
     * Повадки из настроек: объём истории, стикеры, напоминания. Пишутся из
     * потока следителя за файлом, читаются из потока хода — без volatile
     * новый набор мог не дойти до инструментов.
     */
    private volatile Config.Behaviour behaviour =
            new Config.Behaviour(2000, false, true, false, true,
                    LIVELIER_REMINDER, KAOMOJI_EVERY);

    /**
     * Чаты, открытые за этот ход. Для Telegram «открытый чат» — это состояние:
     * пока он открыт, туда идут обновления и отметки прочтения. Оставлять их
     * открытыми навсегда — значит выглядеть человеком, у которого раскрыты
     * сразу все переписки.
     */
    private final Set<Long> opened = ConcurrentHashMap.newKeySet();

    /**
     * Кто хочет знать, что она зашла в чат. Открытая переписка ложится в контекст
     * целиком, так что для памяти это тот же разговор, что и входящее сообщение.
     */
    private volatile Consumer<TdApi.Chat> onChatEntered = chat -> { };

    /** Заметки о себе за этот разговор: копит их инструмент, разбирает ночью. */
    private TraitSignals traitSignals;

    /** Дневник — чтобы подсказать ей её же прежнюю формулировку той же черты. */
    private Diary traitDiary;

    /** Наводки владельца: кому писать первой и какие каналы трогать разрешено. */
    private final OwnerLeads leads = new OwnerLeads();

    private final MediaCaptureTools mediaCapture;
    private final ChannelTools channels;
    private final StoryTools stories;
    private final DiscoveryTools discovery;
    private final MessageTools messages;

    public TelegramTools(Telegram telegram, TelegramActions actions, ChatScreen screen,
                         Lockdown lockdown, AntiRepeat antiRepeat) {
        this.telegram = telegram;
        this.actions = actions;
        this.screen = screen;
        this.lockdown = lockdown;
        this.antiRepeat = antiRepeat;
        this.rhythm = new TypingRhythm(random);
        this.stickers = new StickerTools(telegram, actions, screen);
        this.stickers.allowedTo(chatId -> allowed(telegram.chatCached(chatId)));
        this.mediaCapture = new MediaCaptureTools(telegram, actions, () -> media);
        this.channels = new ChannelTools(telegram, actions, screen, antiRepeat, leads,
                this::allowed, () -> writingChatId);
        this.stories = new StoryTools(telegram, actions, this::allowed,
                () -> media, mediaCapture::galleryPath);
        this.discovery = new DiscoveryTools(telegram, actions, screen, leads, this::allowed);
        this.messages = new MessageTools(telegram, actions, screen, lockdown, antiRepeat,
                rhythm, random, () -> behaviour, () -> writingChatId,
                mediaCapture::galleryPath, mediaCapture::voiceDirPath,
                mediaCapture::hasCamera, mediaCapture::hasVoice);
    }

    public void behaviour(Config.Behaviour behaviour) {
        this.behaviour = behaviour;
    }

    /** Ход закончен: выходим из всех чатов, куда заходили. */
    public void closeOpened() {
        writingChatId = 0;
        for (Long chatId : opened) {
            try {
                actions.stopTyping(chatId);
                actions.closeChat(chatId);
            } catch (RuntimeException e) {
                log.debug("Чат {} не закрылся: {}", chatId, e.getMessage());
            }
        }
        opened.clear();
    }

    public void onChatEntered(Consumer<TdApi.Chat> listener) {
        this.onChatEntered = listener;
    }

    /** Заметки подключаются при настройке: без копилки писать их некуда. */
    public void traitSignals(TraitSignals signals) {
        this.traitSignals = signals;
    }

    public OwnerLeads leads() {
        return leads;
    }

    public void traitDiary(Diary diary) {
        this.traitDiary = diary;
    }

    public StickerTools stickers() {
        return stickers;
    }

    public void actingOnImpulse(BooleanSupplier flag) {
        discovery.actingOnImpulse(flag);
    }

    public void gallery(Path gallery) {
        mediaCapture.gallery(gallery);
    }

    public void camera(ImageGenerator camera, PhotoOutcome outcome) {
        mediaCapture.camera(camera, outcome == null ? null : outcome::report);
    }

    public Tool takePhoto(long chatId) {
        return mediaCapture.takePhoto(chatId);
    }

    public void voice(VoiceGenerator voice, Path voiceDir, Supplier<String> speechPrompt) {
        mediaCapture.voice(voice, voiceDir, speechPrompt);
    }

    public Tool recordAudio(long chatId) {
        return mediaCapture.recordAudio(chatId);
    }

    /** Зрение появляется позже клиента, поэтому подключается отдельно. */
    public void media(TelegramMedia media) {
        this.media = media;
        stickers.media(media);
    }

    public void storyFeed(Stories storyFeed) {
        stories.storyFeed(storyFeed);
    }

    public Tool chatPhoto(long chatId) {
        return mediaCapture.chatPhoto(chatId);
    }

    /**
     * Название чата придумал не он: в личном чате это имя, которое человек о себе
     * написал, а название группы — то, что дал ему админ. Описание инструмента
     * модель читает как указание, поэтому название входит в него одной строкой и
     * без чужой разметки. Видно пакету: проверять можно без Telegram.
     */
    static String openingDescription(String rawTitle) {
        String title = Markup.attribute(rawTitle);
        return title.isEmpty()
                ? "Opens the chat from the notification and shows recent messages."
                : "Open \"" + title + "\" chat. Use this if you'd like to reply or see messages.";
    }

    /**
     * Открывает чат: показывает переписку и подменяет набор инструментов на те,
     * что доступны внутри этого чата.
     */
    public Tool open(long chatId) {
        // в описании — имя чата: по нему видно, кто написал, ещё до открытия
        String title = "";
        try {
            title = telegram.chatCached(chatId).title;
        } catch (RuntimeException e) {
            log.debug("Название чата {} недоступно", chatId);
        }
        return Tool.named("open")
                .describedAs(openingDescription(title))
                .buildContextual((arguments, addTool) -> {
            writingChatId = 0;
            TdApi.Chat chat = telegram.chat(chatId);
            if (!allowed(chat)) {
                // проверка и здесь, а не только на входящих: найдя человека поиском,
                // она открыла бы чат по идентификатору и написала бы в обход запрета
                log.info("Чат {} вне круга общения — не открываю", chatId);
                return "No such chat.";
            }
            actions.setOnline(true);   // зашла в Telegram — это видно собеседнику
            actions.openChat(chatId);
            opened.add(chatId);
            leads.vouch(chatId);
            onChatEntered.accept(chat);

            List<TdApi.Message> history = recentEnough(telegram.history(chatId, HISTORY_DEPTH));
            var view = new MessageFormatter.ChatView(telegram.myId(), chat.lastReadInboxMessageId);
            ChatScreen.Screen rendered = screen.render(chat, history, view);

            actions.markRead(chatId, history.stream().mapToLong(message -> message.id).toArray());

            // свои прошлые реплики — чтобы не повторяться и после перезапуска.
            // В канале она постит от имени чата, а не от имени пользователя: без
            // этой ветки проверка повторов в канале стартовала бы пустой лентой
            history.stream()
                    .filter(message -> message.senderId instanceof TdApi.MessageSenderUser person
                            && person.userId == telegram.myId()
                            || message.senderId instanceof TdApi.MessageSenderChat author
                            && author.chatId == chatId)
                    .filter(message -> message.content instanceof TdApi.MessageText)
                    .forEach(message -> antiRepeat.remember(chatId, ((TdApi.MessageText) message.content).text.text));

            // пустой чат — это человек, с которым она ещё не говорила ни разу.
            // Заговаривать с незнакомыми первой можно разрешить настройкой,
            // но по умолчанию это выключено: слишком легко написать не туда.
            // Наводка владельца («глянь кента t.me/friend» в его ходу) включает
            // исключение для конкретного человека на весь разговор
            boolean stranger = history.isEmpty() && rendered.kind() == ChatKind.DM
                    && !lockdown.isOwner(chat);
            if (stranger && !behaviour.writeToNewPeople() && !leads.allows(chatId)) {
                log.info("Чат {} пуст, а писать незнакомым не разрешено", chatId);
                return "This chat is empty — you have never talked to this person. "
                        + "You cannot write to them. Go back to a chat you already have.";
            }

            addTool.accept(searchMessages(chatId, view));
            addTool.accept(messagesAround(chatId, view));
            addWritingTools(rendered.kind(), chatId, addTool);
            addTool.accept(chatPhoto(chatId));
            addTool.accept(react(chatId));
            if (behaviour.stickers()) {
                addTool.accept(stickers.save());
            }
            addTool.accept(forward(chatId));
            addTool.accept(blockChat(chatId));
            // своё избранное показывается сразу: иначе на один стикер она
            // тратит ещё два обращения к модели — список и отправку
            String screen = rendered.text() + (behaviour.stickers() ? stickers.favourites() : "");
            if (stranger) {
                // здесь ещё ничего не сказано: без опоры на разговор легко
                // написать что-то невпопад или не тому
                return screen + "\n\nThis chat is empty! Only proceed if you looked up a @username "
                        + "and it led you here. Write only what you have to say yourself. If you then go back "
                        + "to the original chat, remember you have already sent a message here.";
            }
            return screen;
        });
    }

    void addWritingTools(ChatKind kind, long chatId, Consumer<Tool> addTool) {
        writingChatId = chatId;
        if (kind == ChatKind.CHANNEL) {
            if (channels.canPostToChannel(chatId)) {
                addTool.accept(postToChannel(chatId));
            }
            return;
        }
        addTool.accept(send(chatId));
        if (mediaCapture.hasVoice()) {
            addTool.accept(recordAudio(chatId));
        }
        if (mediaCapture.hasCamera()) {
            addTool.accept(takePhoto(chatId));
        }
        if (behaviour.stickers()) {
            addTool.accept(stickers.send(chatId));
        }
        addTool.accept(editMessage(chatId));
        addTool.accept(deleteMessage(chatId));
    }

    public void channelsPosting(boolean enabled) {
        channels.channelsPosting(enabled);
    }

    void canPostInChannel(LongPredicate check) {
        channels.canPostInChannel(check);
    }

    public void channelPostCooldown(Duration cooldown) {
        channels.channelPostCooldown(cooldown);
    }

    void clock(Supplier<Instant> clock) {
        channels.clock(clock);
    }

    public void onChannelPublished(LongConsumer listener) {
        channels.onChannelPublished(listener);
    }

    public Tool postToChannel(long chatId) {
        return channels.postToChannel(chatId);
    }

    public void seedChannelMemory(long chatId, List<String> posts) {
        channels.seedChannelMemory(chatId, posts);
    }

    public String publishToOwnChannel(long chatId, String text) {
        return channels.publishToOwnChannel(chatId, text);
    }

    String publishToOwnChannel(long chatId, String text, Supplier<TdApi.Chat> chat,
                               LongUnaryOperator confirmedId) {
        return channels.publishToOwnChannel(chatId, text, chat, confirmedId);
    }

    Tool postToChannel(long chatId, Supplier<TdApi.Chat> chat, LongUnaryOperator confirmedId) {
        return channels.postToChannel(chatId, chat, confirmedId);
    }

    public Tool send(long chatId) {
        return messages.send(chatId);
    }

    List<String> piecesToSend(long chatId, String text) {
        return messages.piecesToSend(chatId, text);
    }

    /**
     * История чата ограничивается объёмом текста, а не числом сообщений.
     * Тридцать длинных постов из канала — это уже перебор контекста, а тридцать
     * «ок» — наоборот, слишком мелкий кусок разговора.
     *
     * @param history от старых к свежим
     */
    private List<TdApi.Message> recentEnough(List<TdApi.Message> history) {
        int budget = behaviour.chatHistoryLength();
        int taken = 0;
        int from = history.size();
        while (from > 0) {
            taken += MessageFormatter.contentOf(history.get(from - 1).content).length();
            from--;
            if (taken >= budget) {
                break;
            }
        }
        return history.subList(from, history.size());
    }

    public Tool react(long chatId) {
        return messages.react(chatId);
    }

    Tool react(long chatId, LongFunction<Optional<TdApi.Message>> target) {
        return messages.react(chatId, target);
    }

    public Tool chatList() {
        return discovery.chatList();
    }

    public Tool searchChats() {
        return discovery.searchChats();
    }

    public Tool joinChannel() {
        return channels.joinChannel();
    }

    public Tool leaveChannel() {
        return channels.leaveChannel();
    }

    String channelMembership(JsonNode arguments, boolean join,
                             LongFunction<TdApi.Chat> chats,
                             Predicate<TdApi.Chat> circle) {
        return channels.channelMembership(arguments, join, chats, circle);
    }

    static String foundAnswer(String query, Telegram.Found found, Predicate<TdApi.Chat> inCircle) {
        return DiscoveryTools.foundAnswer(query, found, inCircle);
    }

    public Tool contactList() {
        return discovery.contactList();
    }

    public Tool viewStories() {
        return stories.viewStories();
    }

    static String feedOf(List<Stories.Entry> entries,
                         Function<Long, Optional<TdApi.Chat>> chats,
                         Predicate<TdApi.Chat> permitted,
                         BiFunction<TdApi.Chat, Integer, String> opener, boolean hasEyes) {
        return StoryTools.feedOf(entries, chats, permitted, opener, hasEyes);
    }

    static String feedOf(List<String> lines, List<String> seen) {
        return StoryTools.feedOf(lines, seen);
    }

    static String watchedOf(long chatId, int storyId, String title, String seen) {
        return StoryTools.watchedOf(chatId, storyId, title, seen);
    }

    static boolean worthTelling(String seen) {
        return StoryTools.worthTelling(seen);
    }

    static String storyLine(Stories.Entry entry, String title, String kind) {
        return StoryTools.storyLine(entry, title, kind);
    }

    public Tool watchStory() {
        return stories.watchStory();
    }

    static String blindStory(String read, String question) {
        return StoryTools.blindStory(read, question);
    }

    static String watched(long chatId, int storyId, String seen) {
        return StoryTools.watched(chatId, storyId, seen);
    }

    static int storyIdAt(JsonNode arguments) {
        return StoryTools.storyIdAt(arguments);
    }

    public Tool postStory(StoryAudience audience) {
        return stories.postStory(audience);
    }

    static String postStoryDescription(StoryAudience audience) {
        return StoryTools.postStoryDescription(audience);
    }

    static String missingGalleryPhoto() {
        return StoryTools.missingGalleryPhoto();
    }

    static String postRefusal(TdApi.CanPostStoryResult result) {
        return StoryTools.postRefusal(result);
    }

    public Tool saveContact() {
        return discovery.saveContact();
    }

    /** Открытие чата по идентификатору — так она пишет первой. */
    public Tool openById() {
        return Tool.named("open_chat_by_id")
                .describedAs("Opens a chat by its id. Use get_telegram_chats or search_chats to find the id. "
                        + "Opening another chat replaces the previously opened one.")
                .requiredInteger("chat_id", "Id of the chat to open. Take it from get_telegram_chats "
                        + "or search_chats — a message_id is a different thing and will not work here.")
                .buildContextual((arguments, addTool) -> {
                    // два разных чата за один шаг — верный признак путаницы,
                    // и следом за этим сообщение уходит не тому
                    if (CurrentStep.countOf("open_chat_by_id") > 1) {
                        return "You can only open one chat at a time. Open one, finish there, then move on.";
                    }
                    long chatId = Numbers.longAt(arguments, "chat_id", 0);
                    try {
                        return open(chatId).call(arguments, addTool);
                    } catch (RuntimeException e) {
                        return notFound(e) ? noSuchChat(chatId) : rethrow(e);
                    }
                });
    }

    private static boolean notFound(RuntimeException e) {
        return String.valueOf(e.getMessage()).toLowerCase().contains("chat not found");
    }

    private static String rethrow(RuntimeException e) {
        throw e;
    }

    /**
     * «Chat not found» — единственное, что она видела, и по этому ответу нельзя
     * понять, что делать дальше: за месяц она одиннадцать раз пробовала открыть
     * чат по числу, которое чатом не было (чаще всего — по message_id, они в
     * разметке выглядят такими же длинными числами). Ответ должен говорить,
     * где взять настоящий идентификатор.
     */
    static String noSuchChat(long chatId) {
        log.info("Чат {} не найден — похоже, это не идентификатор чата", chatId);
        return "There is no chat with id " + chatId + ". That number is not a chat id — a message_id, "
                + "or an id you recalled from somewhere, will not work here. Find the chat first: "
                + "search_chats by name, or get_telegram_chats to list them, and take chat_id from there.";
    }

    public Tool forward(long fromChatId) {
        return messages.forward(fromChatId);
    }

    Tool forward(long fromChatId, LongFunction<TdApi.Chat> chats,
                 LongPredicate contacts,
                 BiPredicate<Long, Long> messageExists) {
        return messages.forward(fromChatId, chats, contacts, messageExists);
    }

    public Tool editMessage(long chatId) {
        return messages.editMessage(chatId);
    }

    public Tool deleteMessage(long chatId) {
        return messages.deleteMessage(chatId);
    }

    /**
     * Заметка о себе — то, из чего характер растёт днём, а ночью закрепляется.
     * В наборе она живёт только при включённом росте личности: выключенная
     * заметка не выдаётся вовсе, чтоб не съедать место в схеме.
     */
    public Tool recordTraitSignal() {
        return Tool.named("record_trait_signal")
                .describedAs("Note a lasting detail about yourself that showed up in conversation: a habit, a taste, "
                        + "a way of answering or joking that lands well with the person. Call it when such a detail "
                        + "actually shows itself, not for every ordinary message. The note is kept and weighed at "
                        + "night together with your other notes.")
                .requiredString("kind", "What kind of observation this is: \"hurt\", \"joy\", \"preference\", "
                        + "\"attitude\", \"fear\", \"pride\" — whatever fits.")
                .requiredString("trait", "The trait or preference it reveals, in your own short wording — like "
                        + "\"gets defensive when teased\". Notes about the same trait add up even when you word "
                        + "them differently.")
                .optionalNumber("valence", "How pleasant it felt, from -1 (it stung) to 1 (it warmed you). Default 0.")
                .optionalNumber("intensity", "How strongly it hit you, from 0 (barely noticed) to 1 (hit deep). "
                        + "Default 0.5.")
                .optionalString("subject", "Who the note is about: a name or a nickname. Omit it for a note about "
                        + "yourself or people in general.")
                .build(arguments -> {
                    if (traitSignals == null) {
                        return "Noting is disabled right now. Continue as usual.";
                    }
                    String kind = clipped(Markup.attribute(arguments.path("kind").asText("")), TRAIT_KIND_LIMIT);
                    String trait = clipped(Markup.attribute(arguments.path("trait").asText("")), TRAIT_LIMIT);
                    if (kind.isEmpty() || trait.isEmpty()) {
                        throw new LowQualityException("Нужны и что за событие, и какая черта.");
                    }
                    double valence = Math.max(-1, Math.min(1, arguments.path("valence").asDouble(0)));
                    double intensity = Math.max(0, Math.min(1, arguments.path("intensity").asDouble(0.5)));
                    String subject = clipped(
                            Markup.attribute(arguments.path("subject").asText("")), TRAIT_SUBJECT_LIMIT);
                    long before = sameTraitCount(trait);
                    traitSignals.add(new TraitSignal(
                            kind, trait, valence, intensity, subject, Instant.now().toString()));
                    log.info("Заметка о себе: {} ({}, {})", trait, kind,
                            subject.isEmpty() ? "про себя вообще" : "про " + subject);
                    if (before == 0) {
                        return "Noted. It will be weighed at night together with your other notes.";
                    }
                    return ("Noted — you have noticed this trait %s before; the notes add up.")
                            .formatted(before == 1 ? "once" : before + " times");
                });
    }

    /** Заметка уходит в промпт ночного роста одной строкой — длинная там нечитаема. */
    private static String clipped(String text, int limit) {
        return text.length() > limit ? text.substring(0, limit).strip() : text;
    }

    /**
     * Сколько раз эта же черта уже записана — по совпадению формулировки, без
     * сети. Копилка считается вместе с дневником: заметка, сделанная час
     * назад, в дневник ещё не дошла, а повтором уже считается.
     */
    private long sameTraitCount(String trait) {
        long pending = traitSignals.countSame(trait);
        if (traitDiary == null) {
            return pending;
        }
        String marker = trait.strip().toLowerCase();
        return pending + traitDiary.query(new double[0]).stream()
                .flatMapToLong(match -> match.entry().metadata().signals().stream()
                        .filter(signal -> signal.trait().strip().toLowerCase().equals(marker))
                        .mapToLong(signal -> 1))
                .sum();
    }

    /** Крайняя мера против того, кто не понимает отказа. */
    public Tool blockChat(long chatId) {
        return Tool.named("remove_and_ban_chat")
                .describedAs("""
                Removes this chat from your list; for a private chat it also stops that person from writing to you.
                Use this if:
                - you dislike this chat and this person;
                - they are consistently rude to you (consult #ask before deciding);
                - they are needy: asking you to roleplay, to write code, to solve their tasks.
                You are not an assistant. It is fine to close a door.
                Closing the chat ends this conversation for you: the turn stops there, so there is nothing
                left to wait or pause for.""")
                .mutating()
                .build(arguments -> {
                    if (lockdown.isOwner(chatId)) {
                        // единственный человек, которого нельзя закрыть
                        return "This is your person. You cannot block this chat.";
                    }
                    actions.blockAndLeave(chatId);
                    log.info("Чат {} заблокирован", chatId);
                    return "Chat blocked.";
                });
    }

    public Tool searchMessages(long chatId, MessageFormatter.ChatView view) {
        return discovery.searchMessages(chatId, view);
    }

    public Tool messagesAround(long chatId, MessageFormatter.ChatView view) {
        return discovery.messagesAround(chatId, view);
    }

    static boolean isHers(TdApi.Message message, long myId) {
        return MessageTools.isHers(message, myId);
    }

    static String ownMessageRefusal(TdApi.Message message) {
        return MessageTools.ownMessageRefusal(message);
    }

    static boolean tooMany(List<Long> ids) {
        return MessageTools.tooMany(ids);
    }

    static String nothingFound(String query) {
        return DiscoveryTools.nothingFound(query);
    }

    private boolean allowed(TdApi.Chat chat) {
        // лямбда, а не ссылка на метод: ссылка разыменовала бы telegram сразу,
        // а каналы и пересылку проверяют в том числе без клиента Telegram
        return ToolHelpers.allowed(chat, lockdown, userId -> telegram.isContact(userId));
    }

    void fixTypo(long chatId, long sentMessageId, String correct,
                 RandomGenerator random, LongPredicate pause) {
        messages.fixTypo(chatId, sentMessageId, correct, random, pause);
    }

    String textSendResult(int inARow, long messageId) {
        return messages.textSendResult(inARow, messageId);
    }

    static String livelinessAdvice(List<String> options, double chance, RandomGenerator random) {
        return MessageTools.livelinessAdvice(options, chance, random);
    }

    static boolean isPlainFilename(String name) {
        return ToolHelpers.isPlainFilename(name);
    }

    static Path fileInside(Path folder, String name) {
        return ToolHelpers.fileInside(folder, name);
    }
}
