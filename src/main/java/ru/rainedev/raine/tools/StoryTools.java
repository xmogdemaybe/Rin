package ru.rainedev.raine.tools;

import com.fasterxml.jackson.databind.JsonNode;
import it.tdlight.jni.TdApi;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.Numbers;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.phone.Markup;
import ru.rainedev.raine.telegram.Stories;
import ru.rainedev.raine.telegram.StoryAudience;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;
import ru.rainedev.raine.vision.TelegramMedia;

final class StoryTools {

    private static final Logger log = LoggerFactory.getLogger(StoryTools.class);

    /** Столько строк ленты историй уходит в ответ разом: дальше — простыня. */
    static final int STORY_FEED_LIMIT = 40;

    /**
     * Столько историй лента открывает сама за один вызов. Считаются попытки, а не
     * только удачные исходы: каждая — это запрос к модели зрения, длящийся
     * секунды, и вызов мог бы ждать дольше самого разговора. Остальные она
     * открывает по списку, если сочтёт нужным.
     */
    static final int STORY_AUTO_WATCH = 2;

    /**
     * История протухла — её уже не видно. В ленте она остаётся обложкой:
     * развёрнуть её значило бы отчитаться просмотром, которого не было.
     * Видно пакету: лента сверяется с этим словом.
     */
    static final String STORY_GONE = "That story is gone — they expire after a day or two.";

    /** Сутки — обычный срок истории; дольше её держит только премиум. */
    private static final int STORY_PERIOD = 86400;

    private final Telegram telegram;
    private final TelegramActions actions;
    private final Predicate<TdApi.Chat> allowed;
    private final Supplier<TelegramMedia> media;
    private final Supplier<Path> gallery;
    private Stories storyFeed;

    StoryTools(Telegram telegram, TelegramActions actions, Predicate<TdApi.Chat> allowed,
               Supplier<TelegramMedia> media, Supplier<Path> gallery) {
        this.telegram = telegram;
        this.actions = actions;
        this.allowed = allowed;
        this.media = media;
        this.gallery = gallery;
    }

    /** Лента историй приходит обновлениями из Telegram: без неё смотреть нечего. */
    void storyFeed(Stories storyFeed) {
        this.storyFeed = storyFeed;
    }

    /**
     * Лента историй: кто сейчас что выложил — и что правда видно на свежих.
     * <p>
     * Наружу выходят только чаты из круга общения: иначе список рассказал бы,
     * кто именно выложил историю, тому, с кем говорить не разрешено.
     * <p>
     * Несколько первых непросмотренных открываются здесь же: обложка ничего не
     * рассказывает, и без просмотра оставалось бы выбирать — молчать о чужой
     * жизни или выдумывать её.
     */
    Tool viewStories() {
        return Tool.simple("view_stories",
                "Shows whose stories are up right now and opens the freshest unseen ones for you: what is really "
                        + "in an opened story is written out under the list. A line with an unseen count is still "
                        + "a cover — open it with watch_story, taking chat_id and first_story_id from the list. "
                        + "A line with unseen=\"0\" has been watched through already. Opening a story is counted "
                        + "to its author as a view.",
                arguments -> {
                    if (storyFeed == null) {
                        return "Stories are turned off.";
                    }
                    TelegramMedia current = media.get();
                    return feedOf(storyFeed.feed(), this::cachedChat, allowed, this::watch,
                            current != null && current.sees());
                });
    }

    /** Чат по номеру; пусто — чата не видно, и его истории в ленту не идут. */
    private Optional<TdApi.Chat> cachedChat(long chatId) {
        try {
            return Optional.ofNullable(telegram.chatCached(chatId));
        } catch (RuntimeException e) {
            log.debug("Чат {} не достать: {}", chatId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Лента из записей Telegram: строка на каждый чат плюс до
     * {@code STORY_AUTO_WATCH} открытий. Цикл вынесен из тела тулзы, чтобы
     * лимит проверяли настоящим прогоном, а не числом в тесте: чаты, круг
     * общения и открытие приходят функциями.
     *
     * @param chats     чем достать чат по номеру; пусто — чата не видно
     * @param permitted чем отсеять тех, кому показывать нечего
     * @param opener    чем открыть историю; возвращает то, что в ней разглядели
     * @param hasEyes   есть чем смотреть: вслепую просмотр не ставят
     */
    static String feedOf(List<Stories.Entry> entries,
                         Function<Long, Optional<TdApi.Chat>> chats,
                         Predicate<TdApi.Chat> permitted,
                         BiFunction<TdApi.Chat, Integer, String> opener, boolean hasEyes) {
        List<String> lines = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        // лимит считает попытки, а не успехи: иначе лента, где половина историй
        // протухла, открывала бы за один вызов каждую непросмотренную
        int attempts = 0;
        for (Stories.Entry entry : entries) {
            TdApi.Chat chat = chats.apply(entry.chatId()).orElse(null);
            if (chat == null || !permitted.test(chat)) {
                continue;
            }
            lines.add(storyLine(entry, chat.title, ToolHelpers.kindOf(chat)));
            // открывают только там, где есть глаза: вслепую просмотр засчитали бы
            // автору, а за ним ничего не стоит
            if (entry.unseen() > 0 && attempts < STORY_AUTO_WATCH && hasEyes) {
                attempts++;
                String looked;
                try {
                    looked = opener.apply(chat, entry.first());
                } catch (RuntimeException e) {
                    // одна не открылась — лента остаётся обложками: список без
                    // одной истории лучше отказа всей ленты
                    log.debug("Историю {} чата {} не разглядела: {}", entry.first(), chat.id, e.getMessage());
                    continue;
                }
                if (worthTelling(looked)) {
                    seen.add(watchedOf(chat.id, entry.first(), chat.title, looked));
                }
            }
        }
        return feedOf(lines, seen);
    }

    /**
     * Ответ ленты из готовых строк. Telegram пополняет её весь день, и список
     * мог бы разрастись до сотен чатов — тогда он занял бы полконтекста.
     * Показываем начало, а остаток называем вслух: молчаливый обрезок модель
     * прочла бы как «больше никого нет». Открытые истории названы здесь же:
     * без этого слова обложку пересказывают по памяти, будто её смотрели.
     * Видно пакету: склейку проверяют без Telegram.
     */
    static String feedOf(List<String> lines, List<String> seen) {
        if (lines.isEmpty()) {
            return "No one has stories up right now.";
        }
        int shown = Math.min(STORY_FEED_LIMIT, lines.size());
        String watched = seen.isEmpty()
                ? "Nothing was opened here just now. A line with unseen=\"0\" is watched through: opening "
                        + "one again would fetch nothing new. Anyone with an unseen count is still a cover — "
                        + "what it shows has not been seen, so before saying what a story shows, watch it "
                        + "with watch_story or say you have not looked."
                : "These were opened just now, and this is what is really in them:\n"
                        + String.join("", seen)
                        + "The ids named there have already been seen. If a detail is missing, ask watch_story "
                        + "again with a question instead of describing them from memory. A line with "
                        + "unseen=\"0\" is watched through as well; anyone else there is still a cover: "
                        + "nothing of theirs has been seen. Say you have not looked, or open one with "
                        + "watch_story.";
        String answer = "These people have stories right now:\n<stories>\n"
                + String.join("", lines.subList(0, shown)) + "</stories>\n" + watched;
        return shown == lines.size()
                ? answer
                : answer + "\nThe list is cut short: %d more are up but not shown here."
                        .formatted(lines.size() - shown);
    }

    /**
     * Развёрнутая история в ответе ленты: чья она и что в ней видно. Номер рядом
     * с чатом нужен, чтобы она различала, что уже смотрела: без этого второй
     * взгляд берётся из памяти и дорисовывает картинку.
     * <p>
     * Видно пакету: разметку проверяют без Telegram.
     */
    static String watchedOf(long chatId, int storyId, String title, String seen) {
        return "<watched chat_id=\"" + chatId + "\" story_id=\"" + storyId
                + "\" title=\"" + Markup.attribute(title) + "\">\n" + seen.strip() + "\n</watched>\n";
    }

    /**
     * Стоит ли показывать историю развёрнуто. Протухшую не стоят: лента
     * отчиталась бы просмотром, за которым ничего не было, а обложка и так
     * скажет, что человек что-то выкладывал.
     * <p>
     * Видно пакету: решение проверяют без Telegram.
     */
    static boolean worthTelling(String seen) {
        return !seen.equals(STORY_GONE);
    }

    /** Строка ленты. Видно пакету: круг общения и разметку проверяют без Telegram. */
    static String storyLine(Stories.Entry entry, String title, String kind) {
        StringBuilder out = new StringBuilder("<story chat_id=\"").append(entry.chatId())
                .append("\" title=\"").append(Markup.attribute(title))
                .append("\" kind=\"").append(kind)
                .append("\" total=\"").append(entry.total())
                .append("\" unseen=\"").append(entry.unseen()).append('"');
        // непросмотренные важнее прочих: смотреть начинают с них. Номер дают
        // только им: у просмотренного до конца открывать нечего
        if (entry.unseen() > 0) {
            out.append(" first_story_id=\"").append(entry.first()).append('"');
        }
        return out.append("/>\n").toString();
    }

    /**
     * Просмотр одной истории. Лента открывает их тем же путём, поэтому тело
     * одно: в двух копиях закрытие истории и отметка в логе разъехались бы.
     */
    Tool watchStory() {
        return Tool.named("watch_story")
                .describedAs("Watches one story: opens it, looks at the photo or the video, reads the caption and "
                        + "anything attached to it. The author sees that you have watched it. With a question it "
                        + "becomes a closer look: the same picture is examined again and answers only that, so a "
                        + "detail the first pass missed is worth asking for.")
                .requiredInteger("chat_id", "Chat id of the person, from view_stories")
                .requiredInteger("story_id", "Story id, from view_stories")
                .optionalString("question", "What exactly to look for — «what does the sign say», «how many "
                        + "people are there». Leave empty for a plain retelling.")
                .build(arguments -> {
                    long chatId = Numbers.longAt(arguments, "chat_id", 0);
                    int storyId = storyIdAt(arguments);
                    if (chatId == 0 || storyId == 0) {
                        return "Provide chat_id and story_id from view_stories.";
                    }
                    if (media.get() == null) {
                        // разбор вложений не подключён вовсе: смотреть нечем, а
                        // открывать историю всё равно нельзя — автор увидел бы
                        // просмотр, за которым ничего не стоит
                        return "You cannot look at stories: your vision is turned off.";
                    }
                    TdApi.Chat chat;
                    try {
                        chat = telegram.chat(chatId);
                    } catch (RuntimeException e) {
                        return "No such chat.";
                    }
                    if (!allowed.test(chat)) {
                        log.info("История чата {} вне круга общения — не смотрю", chatId);
                        return "No such chat.";
                    }
                    return watch(chat, storyId, arguments.path("question").asText("").strip());
                });
    }

    /**
     * Открыть, разглядеть и закрыть одну историю.
     * <p>
     * Смотрят между открытием и закрытием: разбор фото или ролика занимает
     * несколько секунд, и это честная длина просмотра, а не мгновенный пролист.
     */
    private String watch(TdApi.Chat chat, int storyId) {
        return watch(chat, storyId, "");
    }

    /**
     * @param question взгляд ради одного вопроса; пусто — обычный пересказ.
     *                 Такой взгляд не берёт готовое описание из кэша: там лежит
     *                 пересказ общий, ответа на вопрос в нём нет
     */
    private String watch(TdApi.Chat chat, int storyId, String question) {
        TelegramMedia current = media.get();
        TdApi.Story story = telegram.story(chat.id, storyId).orElse(null);
        if (story == null) {
            // истории живут сутки-двое: к этому моменту она могла протухнуть
            return STORY_GONE;
        }
        if (!current.sees()) {
            // глаз нет, но подпись и стикеры — текст: его читают и так.
            // Историю не открывают: автор увидел бы просмотр, за которым
            // ничего не стоит
            return blindStory(current.describeStory(story), question);
        }
        try {
            actions.openStory(chat.id, storyId);
            // в канале роликом считают заставку: там их много на день
            String seen = current.describeStory(story, current.onlyGlanceIn(chat), question);
            log.info("{}", watched(chat.id, storyId, seen));
            return seen;
        } finally {
            // закрытие не должно прятать настоящую причину: история
            // могла не открыться, и ругаться тогда на close бессмысленно
            try {
                actions.closeStory(chat.id, storyId);
            } catch (RuntimeException e) {
                log.debug("Историю {} чата {} не удалось закрыть: {}", storyId, chat.id, e.getMessage());
            }
        }
    }

    /**
     * Ответ, когда текст истории прочитали, а зрения нет: подпись и стикеры —
     * текст, их читают и так. Вопрос про снимок назван неотвеченным явно: иначе
     * модель решила бы, что ответ уже получен, и выдала бы его по памяти.
     * <p>
     * Видно пакету: сборку ответа проверяют без Telegram.
     */
    static String blindStory(String read, String question) {
        return question == null || question.isBlank()
                ? read + "\nYou cannot see the picture — your vision is turned off."
                : read + "\nYour vision is turned off, so the picture was not looked at and your question "
                        + "about it stays unanswered: only the caption and the stickers were read.";
    }

    /**
     * Строчка в лог. «Действия» на шаге показывают только название тулзы, и по
     * ним не понять, открылась история или нет; здесь видны чат, номер и то,
     * что в истории нашлось.
     * <p>
     * Пустого просмотра здесь быть не может: блок истории содержит хотя бы
     * тег, а если смотреть было нечего, об этом говорит его текст.
     * <p>
     * Видно пакету: текст проверяют без Telegram и без зрения.
     */
    static String watched(long chatId, int storyId, String seen) {
        // одной строкой: многострочный просмотр тонет в логе между
        // шагами разговора
        return "Историю %d чата %d открыла: %s".formatted(storyId, chatId,
                seen.strip().replaceAll("\\s*\\n\\s*", " "));
    }

    /**
     * Номер истории. В Telegram он короткий, а модель могла прислать длинный, и
     * обычным приведением к int тот развернулся бы в совсем другой номер:
     * 4294967300 — в четвёртую историю. Просмотр засчитали бы не там, где
     * хотели, и автор увидел бы его. Нуль значит «номера нет» — тот же отказ,
     * что и у пустого поля. Видно пакету: аргументы разбирают без Telegram.
     */
    static int storyIdAt(JsonNode arguments) {
        long id = Numbers.longAt(arguments, "story_id", 0);
        return id > 0 && id <= Integer.MAX_VALUE ? (int) id : 0;
    }

    /**
     * Выкладывание истории. Снимок берут из галереи: сначала его снимают или
     * находят, и только потом решают показать — как в обычном клиенте.
     * <p>
     * До отправки спрашивают разрешение у Telegram: он отвечает причиной,
     * и без неё она гадала бы, подождать сутки или не ждать вовсе.
     *
     * @param audience кому история будет видна — выбирает владелец, а не она
     */
    Tool postStory(StoryAudience audience) {
        return Tool.named("post_story")
                .describedAs(postStoryDescription(audience))
                .requiredString("photo", "Filename of a photo that lies in your gallery")
                .optionalString("caption", "Optional short caption under the photo")
                .mutating()
                .build(arguments -> {
                    String name = arguments.path("photo").asText("").strip();
                    if (!ToolHelpers.isPlainFilename(name)) {
                        return "Filename must be a plain name: no path, no drive letter.";
                    }
                    Path photo = ToolHelpers.fileInside(gallery.get(), name);
                    if (photo == null) {
                        return missingGalleryPhoto();
                    }
                    // история принадлежит чату, а свой чат — это чат с собой
                    long chatId = telegram.myChatId();
                    if (chatId == 0) {
                        return "Your story list is out of reach right now. Try again later.";
                    }
                    String refusal = postRefusal(telegram.canPostStory(chatId).orElse(null));
                    if (!refusal.isEmpty()) {
                        log.info("Историю не выложить: {}", refusal);
                        return refusal;
                    }
                    long storyId = actions.postStory(chatId, photo,
                            arguments.path("caption").asText("").strip(), STORY_PERIOD, audience);
                    log.info("История {} выложена из снимка {} для {}", storyId, name, audience);
                    return "Story posted — visible to %s. It will be up for a day.".formatted(audience.described());
                });
    }

    /**
     * Слова post_story. Камеры среди них нет: галерея живёт независимо от
     * генератора снимков, а take_photo к тому же появляется в наборе только внутри
     * открытого чата — постоянный инструмент не может на него ссылаться.
     * <p>
     * Видно пакету: тексты проверяют без Telegram.
     */
    static String postStoryDescription(StoryAudience audience) {
        return ("Posts a story from your gallery: any photo that already lies there. It stays up for a day "
                + "and is visible to %s. Only one story of yours can be up at a time.")
                .formatted(audience.described());
    }

    /** Файла с таким именем в галерее нет — и сказать надо именно про галерею. */
    static String missingGalleryPhoto() {
        return "There is no photo with that name in your gallery.";
    }

    /**
     * Почему выкладывать нельзя. Пустая строка — можно.
     * Видно пакету: переводить ответы Telegram учатся без самого Telegram.
     */
    static String postRefusal(TdApi.CanPostStoryResult result) {
        return switch (result) {
            case null -> "Telegram did not say whether you can post a story. Try again later.";
            case TdApi.CanPostStoryResultOk ignored -> "";
            case TdApi.CanPostStoryResultPremiumNeeded ignored ->
                    "Posting stories needs Telegram Premium, and you do not have it.";
            case TdApi.CanPostStoryResultBoostNeeded ignored ->
                    "This chat needs more boosts before it can post stories.";
            case TdApi.CanPostStoryResultActiveStoryLimitExceeded ignored ->
                    "You already have a story up. Wait for it to expire — a story lives for a day.";
            case TdApi.CanPostStoryResultWeeklyLimitExceeded ignored ->
                    "You have posted too many stories this week. Try again later.";
            case TdApi.CanPostStoryResultMonthlyLimitExceeded ignored ->
                    "You have posted too many stories this month. Try again later.";
            case TdApi.CanPostStoryResultLiveStoryIsActive ignored ->
                    "Your live story is still running. It has to end before you post another one.";
            default -> "Telegram did not let you post a story right now.";
        };
    }
}
