package ru.rainedev.raine.vision;

import it.tdlight.jni.TdApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import ru.rainedev.raine.phone.Markup;
import ru.rainedev.raine.telegram.Telegram;

/** Описывает истории Telegram: картинку, ролик, подпись и наклеенные стикеры. */
final class StoryMediaDescriber {

    @FunctionalInterface
    interface Look {
        String look(Optional<Integer> fileId, Vision.Kind kind, String question, boolean preview);
    }

    @FunctionalInterface
    interface Watch {
        String watch(Optional<Integer> fileId, boolean withSound, String question);
    }

    /** Что видно, если историю достать не удалось. Текст читает модель, поэтому он английский. */
    private static final String UNREACHABLE = "This story could not be opened — it may have expired or been hidden.";

    /** Файл был, ответа нет: модель отказалась смотреть или разбор не удался. */
    private static final String NO_ANSWER =
            "Looked at the picture and got no answer back — the vision model refused or the look failed. "
                    + "Say you did not get to see it instead of describing it.";

    /** История обещает картинку, а качать нечего: Telegram не прислал файл. */
    private static final String NO_FILE =
            "The story announced a picture but carried no file, so there was nothing to look at. "
                    + "Say you did not get to see it instead of describing it.";

    private final Telegram telegram;
    private final BooleanSupplier sees;
    private final Predicate<TdApi.Message> onlyGlanceIn;
    private final Look look;
    private final Watch watch;

    StoryMediaDescriber(Telegram telegram, BooleanSupplier sees, Predicate<TdApi.Message> onlyGlanceIn,
                        Look look, Watch watch) {
        this.telegram = telegram;
        this.sees = sees;
        this.onlyGlanceIn = onlyGlanceIn;
        this.look = look;
        this.watch = watch;
    }

    String sharedStory(TdApi.Message message, TdApi.MessageStory shared) {
        boolean onlyGlance = onlyGlanceIn.test(message);
        return described(telegram.story(shared.storyPosterChatId, shared.storyId),
                story -> describeStory(story, onlyGlance));
    }

    /**
     * История могла протухнуть или быть скрытой, и пустая строка здесь хуже
     * честного слова: пометка «[история]» остаётся, а содержимого нет — модель
     * додумывает его сама и отвечает так, будто смотрела.
     */
    static String described(Optional<TdApi.Story> story,
                            Function<TdApi.Story, String> seen) {
        return story.map(seen).orElse(UNREACHABLE);
    }

    /**
     * История — не вложение: картинка, подпись и прикреплённые стикеры лежат
     * в отдельном объекте, поэтому смотрят и подписывают её по-своему.
     */
    String describeStory(TdApi.Story story) {
        return describeStory(story, false);
    }

    /**
     * @param onlyGlance ролика не касаться вовсе — только заставка. Так смотрят
     *                   в каналах, где историй много на один день
     */
    String describeStory(TdApi.Story story, boolean onlyGlance) {
        return describeStory(story, onlyGlance, null);
    }

    /**
     * Тот же взгляд вторым проходом — ради одного вопроса.
     * <p>
     * Кэш при этом не трогают: в нём лежит общий пересказ, и ответа на вопрос в
     * нём нет. Сам пересказ от вопроса не портится: узкий ответ в кэш не пишется.
     *
     * @param question на что именно смотреть; пусто — обычный пересказ
     */
    String describeStory(TdApi.Story story, boolean onlyGlance, String question) {
        // вслепую разбирать нечего, и жалобу на формат из пустоты не собрать:
        // ролик цел, просто глаз нет — тогда остаются подпись и стикеры
        boolean hasEyes = sees.getAsBoolean();
        String seen = hasEyes ? seen(story.content,
                file -> look.look(file, Vision.Kind.PHOTO, question, false),
                video -> storyVideo(video, onlyGlance,
                        (file, sound) -> watch.watch(file, sound, question),
                        () -> glanceOf(video,
                                (file, isStill) -> look.look(file, Vision.Kind.VIDEO, question, isStill)))) : "";
        return storyBlock(story, loss(seen, story.content, hasEyes));
    }

    /**
     * Пустота, которую нельзя оставить без слова: модель дописала бы её сама.
     * <p>
     * Причины разные — разная и фраза. Файла не оказалось — винить разбор нельзя;
     * файл был, но ответа нет — тут отказ модели или сбой, и это другой разговор.
     * <p>
     * Иначе обходятся с историей, в которой смотреть было нечего: Telegram сам
     * не разобрал её содержимое. Сбоя не было, и жалоба на него была бы такой же
     * выдумкой, как дорисованный кот, — пустота здесь честнее. Вслепую тоже не
     * жалуются: там картинку не звали вовсе.
     * <p>
     * Видно пакету: подстановку проверяют без зрения и без Telegram.
     */
    static String loss(String seen, TdApi.StoryContent content, boolean hasEyes) {
        if (!hasEyes || !wasPicture(content) || (seen != null && !seen.isBlank())) {
            return seen;
        }
        return hasFile(content) ? NO_ANSWER : NO_FILE;
    }

    /** История, где смотреть было бы на что: фото или ролик. */
    private static boolean wasPicture(TdApi.StoryContent content) {
        return content instanceof TdApi.StoryContentPhoto || content instanceof TdApi.StoryContentVideo;
    }

    /** Есть ли что скачивать: файл у фото, у ролика — основной или запасной поток. */
    private static boolean hasFile(TdApi.StoryContent content) {
        return switch (content) {
            case TdApi.StoryContentPhoto photo -> MediaHelpers.largest(photo.photo).isPresent();
            case TdApi.StoryContentVideo video ->
                    !storyFile(video.video).isEmpty() || !storyFile(video.alternativeVideo).isEmpty();
            case null, default -> false;
        };
    }

    /**
     * Заставка ролика истории: один кадр вместо всего разбора.
     * <p>
     * Кадр помечают заставкой — по одному кадру о всём ролике не рассказывают,
     * и модель не должна думать, что посмотрела его.
     * <p>
     * Видно пакету: и выбор файла, и пометку учат проверять без Telegram и без
     * зрения.
     *
     * @param still    взгляд на кадр; вторым аргументом ему говорят, что это
     *                 заставка, а не просмотренный ролик
     */
    static String glanceOf(TdApi.StoryContentVideo content,
                           BiFunction<Optional<Integer>, Boolean, String> still) {
        return content.video == null
                ? ""
                : still.apply(MediaHelpers.thumbnailOf(content.video.thumbnail), true);
    }

    /**
     * Что видно в истории: фото смотрят как фото, видео — как видео, а то, что
     * Telegram сам разобрать не смог, остаётся подписью без картинки.
     * Видно пакету: разбирать содержимое можно без Telegram и без зрения.
     */
    static String seen(TdApi.StoryContent content, Function<Optional<Integer>, String> look,
                       Function<TdApi.StoryContentVideo, String> watch) {
        return switch (content) {
            case TdApi.StoryContentPhoto photo -> look.apply(MediaHelpers.largest(photo.photo));
            case TdApi.StoryContentVideo video -> watch.apply(video);
            case null, default -> "";
        };
    }

    /**
     * Ролик истории.
     * <p>
     * Анимация звука не имеет вовсе, а распознавание речи на тишине не молчит —
     * оно выдумывает субтитры, и они ушли бы в разговор как услышанное.
     * <p>
     * Основной ролик бывает в HEVC, который нашему разборщику не по зубам:
     * когда из него ничего не вышло, пробуют запасной — тот в H.264.
     * Видно пакету: порядок проб учат без Telegram и без зрения.
     *
     * @param watch разбор файла: его номер и слушать ли звук
     */
    static String storyVideo(TdApi.StoryContentVideo content,
                             BiFunction<Optional<Integer>, Boolean, String> watch) {
        boolean withSound = content.video == null || !content.video.isAnimation;
        String seen = watch.apply(storyFile(content.video), withSound);
        if (seen != null && !seen.isBlank()) {
            return seen;
        }
        Optional<Integer> alt = storyFile(content.alternativeVideo);
        if (alt.isEmpty()) {
            return "";
        }
        String fallback = watch.apply(alt, withSound);
        return fallback == null ? "" : fallback;
    }

    /**
     * Тот же ролик, но с решением, смотреть ли его целиком.
     * <p>
     * В канале историй на один день больше, чем сообщений в переписке, и каждая
     * из них на покадровом разборе стоит обращения к зрению на каждый кадр.
     * Видно пакету: правило учат проверять без Telegram и без зрения.
     *
     * @param onlyGlance довольствоваться заставкой, не трогая сам ролик
     * @param watch      разбор файла: его номер и слушать ли звук
     * @param glance     один кадр вместо разбора
     */
    static String storyVideo(TdApi.StoryContentVideo content, boolean onlyGlance,
                             BiFunction<Optional<Integer>, Boolean, String> watch,
                             Supplier<String> glance) {
        return MediaHelpers.watchOrGlance(onlyGlance, () -> storyVideo(content, watch), glance);
    }

    private static Optional<Integer> storyFile(TdApi.StoryVideo video) {
        return MediaHelpers.fileOf(video == null ? null : video.video);
    }

    /**
     * Подпись и стикеры — чужой текст, поэтому они уходят атрибутами: ни кавычек,
     * ни попыток открыть свой блок внутри них не останется.
     */
    static String storyBlock(TdApi.Story story, String seen) {
        StringBuilder out = new StringBuilder("<story");
        String caption = story.caption == null || story.caption.text == null ? "" : story.caption.text;
        if (!caption.isBlank()) {
            out.append(" caption=\"").append(Markup.attribute(caption)).append('"');
        }
        String attached = attached(story.areas);
        if (!attached.isBlank()) {
            out.append(" attached=\"").append(Markup.attribute(attached)).append('"');
        }
        return seen == null || seen.isBlank()
                ? out.append(" />").toString()
                : out.append(">\n").append(seen.strip()).append("\n</story>").toString();
    }

    /**
     * Стикеры на истории рисует сам клиент поверх картинки: ни в файле, ни в кадрах
     * их нет. Ссылка, погода или репост поста видны только здесь.
     * <p>
     * Наполненность полей Telegram оставляет за собой, а слово «null» в описании
     * читалось бы как часть содержания, поэтому при пустом значении называют
     * только тип стикера.
     */
    static String attached(TdApi.StoryArea[] areas) {
        if (areas == null) {
            return "";
        }
        List<String> noted = new ArrayList<>();
        for (TdApi.StoryArea area : areas) {
            if (area == null) {
                continue;
            }
            switch (area.type) {
                case TdApi.StoryAreaTypeLink link -> noted.add(withValue("ссылка", link.url));
                case TdApi.StoryAreaTypeVenue venue ->
                        noted.add(withValue("место", venue.venue == null ? null : venue.venue.title));
                case TdApi.StoryAreaTypeWeather weather -> noted.add(withValue("погода",
                        (weather.emoji == null ? "" : weather.emoji + " ") + "%.0f°".formatted(weather.temperature)));
                case TdApi.StoryAreaTypeMessage ignored -> noted.add("репост сообщения из другого чата");
                case TdApi.StoryAreaTypeSuggestedReaction reaction -> {
                    String emoji = emojiOf(reaction.reactionType);
                    noted.add(emoji.isBlank()
                            ? "предложенная реакция (%d)".formatted(reaction.totalCount)
                            : "предложенная реакция: %s (%d)".formatted(emoji, reaction.totalCount));
                }
                case TdApi.StoryAreaTypeUpgradedGift gift -> noted.add(withValue("подарок", gift.giftName));
                // метка места: координаты, а не название — назвать её «местом»
                // с заголовком было бы выдумкой
                case TdApi.StoryAreaTypeLocation ignored -> noted.add("метка места по координатам");
                // новых типов наклеек Telegram добавляет больше, чем успевает
                // обновиться библиотека: молчание здесь честнее выдуманного имени
                case null, default -> { }
            }
        }
        return String.join("; ", noted);
    }

    /** Плашка без значения остаётся своим названием: «ссылка» честнее, чем «null». */
    private static String withValue(String label, String value) {
        return value == null || value.isBlank() ? label : label + ": " + value;
    }

    private static String emojiOf(TdApi.ReactionType type) {
        return type instanceof TdApi.ReactionTypeEmoji emoji ? emoji.emoji : "";
    }
}
