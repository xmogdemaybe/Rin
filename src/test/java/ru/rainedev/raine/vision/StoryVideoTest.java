package ru.rainedev.raine.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;

import it.tdlight.jni.TdApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Ролик истории смотрят не так, как ролик в переписке: у него есть запасной файл
 * и признак анимации.
 * <p>
 * Анимация звука не имеет вовсе, а распознавание речи на тишине не молчит —
 * оно выдумывает субтитры, и те ушли бы в разговор как услышанное. Основной файл
 * к тому же бывает в HEVC, который нашему разборщику не по зубам: на этот случай
 * Telegram кладёт рядом запасной, в H.264.
 */
class StoryVideoTest {

    /** Что пробовали смотреть и слушали ли при этом звук. */
    private record Attempt(Optional<Integer> file, boolean withSound) {}

    @Test
    void anAnimationIsWatchedWithoutSound() {
        List<Attempt> attempts = new ArrayList<>();

        TelegramMedia.storyVideo(content(story(file(5), true), null), (found, withSound) -> {
            attempts.add(new Attempt(found, withSound));
            return "видео";
        });

        assertEquals(List.of(new Attempt(Optional.of(5), false)), attempts);
    }

    @Test
    void anOrdinaryVideoKeepsItsSound() {
        List<Attempt> attempts = new ArrayList<>();

        TelegramMedia.storyVideo(content(story(file(5), false), null), (found, withSound) -> {
            attempts.add(new Attempt(found, withSound));
            return "видео";
        });

        assertEquals(List.of(new Attempt(Optional.of(5), true)), attempts);
    }

    @Test
    void theAlternativeIsTriedWhenTheMainOneYieldsNothing() {
        // так и выглядит HEVC: кадры не декодируются, и вместо ролика выходит пусто
        List<Attempt> attempts = new ArrayList<>();

        String seen = TelegramMedia.storyVideo(content(story(file(5), false), story(file(9), false)),
                (found, withSound) -> {
                    attempts.add(new Attempt(found, withSound));
                    return found.map(file -> file == 5 ? "" : "видео " + file).orElse("");
                });

        assertEquals("видео 9", seen);
        assertEquals(List.of(new Attempt(Optional.of(5), true), new Attempt(Optional.of(9), true)), attempts);
    }

    @Test
    void theAlternativeIsNotTriedWhenTheMainOneWorked() {
        // запасной ролик — лишний файл и лишние обращения к зрению
        List<Attempt> attempts = new ArrayList<>();

        String seen = TelegramMedia.storyVideo(content(story(file(5), false), story(file(9), false)),
                (found, withSound) -> {
                    attempts.add(new Attempt(found, withSound));
                    return "видео 5";
                });

        assertEquals("видео 5", seen);
        assertEquals(List.of(new Attempt(Optional.of(5), true)), attempts);
    }

    @Test
    void aMissingMainVideoLeavesTheAlternative() {
        // про запасной ролик ничего не известно — значит, и звук у него спрашивают
        List<Attempt> attempts = new ArrayList<>();

        String seen = TelegramMedia.storyVideo(content(null, story(file(9), true)), (found, withSound) -> {
            attempts.add(new Attempt(found, withSound));
            return found.map(file -> "видео " + file).orElse("");
        });

        assertEquals("видео 9", seen);
        assertEquals(List.of(new Attempt(Optional.empty(), true), new Attempt(Optional.of(9), true)), attempts);
    }

    @Test
    void alternativeIsUsedBeforeGlanceWhenMainFails() {
        List<Attempt> attempts = new ArrayList<>();
        AtomicInteger glances = new AtomicInteger();

        String seen = TelegramMedia.storyVideo(content(story(file(5), false), story(file(9), false)),
                false,
                (found, withSound) -> {
                    attempts.add(new Attempt(found, withSound));
                    return found.map(file -> file == 5 ? "" : "видео " + file).orElse("");
                },
                () -> {
                    glances.incrementAndGet();
                    return "заставка";
                });

        assertEquals("видео 9", seen);
        assertEquals(List.of(new Attempt(Optional.of(5), true), new Attempt(Optional.of(9), true)), attempts);
        assertEquals(0, glances.get());
    }

    @Test
    void fallsBackToGlanceAndNotSupportedAfterBothStreamsFail() {
        List<Attempt> attempts = new ArrayList<>();
        AtomicInteger glances = new AtomicInteger();

        String withGlance = TelegramMedia.storyVideo(content(story(file(5), false), story(file(9), false)),
                false,
                (found, withSound) -> {
                    attempts.add(new Attempt(found, withSound));
                    return "";
                },
                () -> {
                    glances.incrementAndGet();
                    return "заставка";
                });

        assertEquals("заставка", withGlance);
        assertEquals(List.of(new Attempt(Optional.of(5), true), new Attempt(Optional.of(9), true)), attempts);
        assertEquals(1, glances.get());

        String nothing = TelegramMedia.storyVideo(content(story(file(5), false), story(file(9), false)),
                false,
                (found, withSound) -> "",
                () -> "");

        assertEquals(MediaHelpers.NOT_SUPPORTED, nothing);
    }

    @Test
    void missingAlternativeSkipsSecondWatchAndFallsBackToGlance() {
        // без запасного файла второй вызов watch лишний — сразу берём заставку
        List<Attempt> attempts = new ArrayList<>();
        AtomicInteger glances = new AtomicInteger();

        String seen = TelegramMedia.storyVideo(content(story(file(5), false), null),
                false,
                (found, withSound) -> {
                    attempts.add(new Attempt(found, withSound));
                    return "";
                },
                () -> {
                    glances.incrementAndGet();
                    return "заставка";
                });

        assertEquals("заставка", seen);
        assertEquals(List.of(new Attempt(Optional.of(5), true)), attempts);
        assertEquals(1, glances.get());
    }

    @Test
    void missingMainWithWorkingAlternativeDoesNotCallGlance() {
        List<Attempt> attempts = new ArrayList<>();
        AtomicInteger glances = new AtomicInteger();

        String seen = TelegramMedia.storyVideo(content(null, story(file(9), true)),
                false,
                (found, withSound) -> {
                    attempts.add(new Attempt(found, withSound));
                    return found.map(file -> "видео " + file).orElse("");
                },
                () -> {
                    glances.incrementAndGet();
                    return "заставка";
                });

        assertEquals("видео 9", seen);
        assertEquals(List.of(new Attempt(Optional.empty(), true), new Attempt(Optional.of(9), true)), attempts);
        assertEquals(0, glances.get());
    }

    @Test
    void onlyGlanceSkipsBothStreams() {
        List<Attempt> attempts = new ArrayList<>();
        AtomicInteger glances = new AtomicInteger();

        String withGlance = TelegramMedia.storyVideo(content(story(file(5), false), story(file(9), false)),
                true,
                (found, withSound) -> {
                    attempts.add(new Attempt(found, withSound));
                    return "видео";
                },
                () -> {
                    glances.incrementAndGet();
                    return "заставка";
                });

        assertEquals("заставка", withGlance);
        assertEquals(List.of(), attempts);
        assertEquals(1, glances.get());

        String blankGlance = TelegramMedia.storyVideo(content(story(file(5), false), story(file(9), false)),
                true,
                (found, withSound) -> {
                    attempts.add(new Attempt(found, withSound));
                    return "видео";
                },
                () -> "");

        assertEquals(MediaHelpers.NOT_SUPPORTED, blankGlance);
        assertEquals(List.of(), attempts);
    }

    private static TdApi.StoryContentVideo content(TdApi.StoryVideo main, TdApi.StoryVideo alternative) {
        TdApi.StoryContentVideo content = new TdApi.StoryContentVideo();
        content.video = main;
        content.alternativeVideo = alternative;
        return content;
    }

    /** Поля заполняем по одному: сигнатуры конструкторов TdApi меняются от версии к версии. */
    private static TdApi.StoryVideo story(TdApi.File file, boolean isAnimation) {
        TdApi.StoryVideo video = new TdApi.StoryVideo();
        video.video = file;
        video.isAnimation = isAnimation;
        return video;
    }

    private static TdApi.File file(int id) {
        TdApi.File file = new TdApi.File();
        file.id = id;
        return file;
    }
}
