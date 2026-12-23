package ru.rainedev.raine.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettingsTest {

    private static Path fileWith(Path dir, String contents) throws IOException {
        Path file = dir.resolve("config.properties");
        Files.writeString(file, contents);
        return file;
    }

    @Test
    void missingSettingsAreAppendedWithTheirExplanation(@TempDir Path dir) throws IOException {
        // иначе о новых настройках можно узнать только из исходников
        Path file = fileWith(dir, "known=уже задано\n");
        Settings settings = Settings.read(file);
        settings.get("known", "по умолчанию", "давно известная");
        settings.get("fresh", "новое", "появилась в этой версии");

        settings.sync();

        String written = Files.readString(file);
        assertTrue(written.contains("# появилась в этой версии"), written);
        assertTrue(written.contains("fresh=новое"), written);
        assertFalse(written.contains("known=по умолчанию"), "уже заданное не переписывается: " + written);
        assertEquals("уже задано", Settings.read(file).get("known", "по умолчанию", "давно известная"));
    }

    @Test
    void settingsAreReadableAfterBeingAppended(@TempDir Path dir) throws IOException {
        Path file = fileWith(dir, "known=1\n");
        Settings settings = Settings.read(file);
        settings.get("fresh", "значение", "пояснение");
        settings.sync();

        assertEquals("значение", Settings.read(file).get("fresh", "другое", "пояснение"));
    }

    @Test
    void requiredSettingSaysWhereToGetIt(@TempDir Path dir) throws IOException {
        Settings settings = Settings.read(fileWith(dir, ""));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> settings.require("api_hash", "ключ приложения с my.telegram.org"));

        assertTrue(failure.getMessage().contains("my.telegram.org"), failure.getMessage());
        assertTrue(failure.getMessage().contains("RAINE_API_HASH"), failure.getMessage());
    }

    @Test
    void numberInsteadOfWordIsRejectedAtStartup(@TempDir Path dir) throws IOException {
        Settings settings = Settings.read(fileWith(dir, "delay=скоро\n"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> settings.integer("delay", 30, "задержка"));

        assertTrue(failure.getMessage().contains("delay"), failure.getMessage());
    }

    @Test
    void valuesAreReadInTheirOwnTypes(@TempDir Path dir) throws IOException {
        Settings settings = Settings.read(fileWith(dir,
                "count=7\nshare=0.25\nflag=true\nwhen=23:30\nwhere=data/diary\n"));

        assertEquals(7, settings.integer("count", 0, ""));
        assertEquals(0.25, settings.fraction("share", 0, ""));
        assertTrue(settings.flag("flag", false, ""));
        assertEquals(java.time.LocalTime.of(23, 30), settings.time("when", "00:00", ""));
        assertEquals(Path.of("data/diary"), settings.path("where", "", ""));
    }

    @Test
    void nothingIsWrittenWhenEverythingIsInPlace(@TempDir Path dir) throws IOException {
        Path file = fileWith(dir, "known=1\n");
        Settings settings = Settings.read(file);
        settings.get("known", "1", "давно известная");

        settings.sync();

        assertEquals("known=1\n", Files.readString(file));
    }

    @Test
    void valueInheritedFromASecretIsNeverAppended(@TempDir Path dir) throws IOException {
        // ключ модели может прийти из переменной среды; дописать его в файл
        // под другим именем — значит оставить секрет на диске молча
        Path file = fileWith(dir, "llm_api_key=sekret-kluch\n");
        Settings settings = Settings.read(file);
        String voiceKey = settings.inherit("voice_api_key",
                settings.require("llm_api_key", "ключ модели"), "ключ синтеза речи");

        settings.sync();

        assertEquals("sekret-kluch", voiceKey);
        String written = Files.readString(file);
        assertFalse(written.contains("voice_api_key"), "унаследованное не дописывается: " + written);
    }

    @Test
    void ownValueWinsOverInheritedOne(@TempDir Path dir) throws IOException {
        Settings settings = Settings.read(fileWith(dir, "voice_api_key=свой\n"));

        assertEquals("свой", settings.inherit("voice_api_key", "общий", "ключ синтеза речи"));
    }

    @Test
    void blankValueMeansTakeTheOneFromTheOtherSetting(@TempDir Path dir) throws IOException {
        // образец в примере конфига легко оставить незакрытым: пустая строка
        // должна означать «как у модели», а не «иди запроси с пустым ключом»
        Settings settings = Settings.read(fileWith(dir, "voice_api_key=\n"));

        assertEquals("общий", settings.inherit("voice_api_key", "общий", "ключ синтеза речи"));
    }

    @Test
    void integerRejectsFractionsOverflowNonFiniteAndBlank(@TempDir Path dir) throws IOException {
        for (String raw : List.of("30.5", "2147483648", "-2147483649", "NaN", "Infinity", "")) {
            Settings settings = Settings.read(fileWith(dir, "delay=" + raw + "\n"));
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> settings.integer("delay", 30, "задержка"), raw);
            assertTrue(failure.getMessage().contains("delay"), failure.getMessage());
        }
    }

    @Test
    void numberRejectsFractionsOverflowAndBlank(@TempDir Path dir) throws IOException {
        for (String raw : List.of("30.5", "9223372036854775808", "-9223372036854775809", "")) {
            Settings settings = Settings.read(fileWith(dir, "owner_id=" + raw + "\n"));
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> settings.number("owner_id", 0, "владелец"), raw);
            assertTrue(failure.getMessage().contains("owner_id"), failure.getMessage());
        }
    }

    @Test
    void fractionRejectsNonFiniteAndBlank(@TempDir Path dir) throws IOException {
        for (String raw : List.of("NaN", "Infinity", "-Infinity", "")) {
            Settings settings = Settings.read(fileWith(dir, "share=" + raw + "\n"));
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> settings.fraction("share", 0.5, "доля"), raw);
            assertTrue(failure.getMessage().contains("share"), failure.getMessage());
        }
    }

    @Test
    void flagAcceptsOnlyTrueOrFalseIgnoringCaseAndWhitespace(@TempDir Path dir) throws IOException {
        assertTrue(Settings.read(fileWith(dir, "flag=true\n")).flag("flag", false, ""));
        assertFalse(Settings.read(fileWith(dir, "flag=FALSE\n")).flag("flag", true, ""));
        assertTrue(Settings.read(fileWith(dir, "flag=\\ True \n")).flag("flag", false, ""));

        for (String raw : List.of("tru", "yes", "1", "")) {
            Settings settings = Settings.read(fileWith(dir, "flag=" + raw + "\n"));
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> settings.flag("flag", false, "флаг"), raw);
            assertTrue(failure.getMessage().contains("flag"), failure.getMessage());
        }
    }

    @Test
    void timeRejectsInvalidStringAndNullFallback(@TempDir Path dir) throws IOException {
        Settings invalid = Settings.read(fileWith(dir, "bedtime=25:99\n"));
        IllegalStateException badFormat = assertThrows(IllegalStateException.class,
                () -> invalid.time("bedtime", "23:00", "отбой"));
        assertTrue(badFormat.getMessage().contains("bedtime"), badFormat.getMessage());

        Settings empty = Settings.read(fileWith(dir, ""));
        IllegalStateException nullFallback = assertThrows(IllegalStateException.class,
                () -> empty.time("bedtime", null, "отбой"));
        assertTrue(nullFallback.getMessage().contains("bedtime"), nullFallback.getMessage());
    }

    @Test
    void pathRejectsBlankNullFallbackAndNulCharacter(@TempDir Path dir) throws IOException {
        for (String raw : List.of("", "\\   ", "data/\u0000diary")) {
            Settings settings = Settings.read(fileWith(dir, "where=" + raw + "\n"));
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> settings.path("where", "data/diary", "путь"), raw);
            assertTrue(failure.getMessage().contains("where"), failure.getMessage());
        }

        Settings empty = Settings.read(fileWith(dir, ""));
        IllegalStateException nullFallback = assertThrows(IllegalStateException.class,
                () -> empty.path("where", null, "путь"));
        assertTrue(nullFallback.getMessage().contains("where"), nullFallback.getMessage());
    }

    @Test
    void typedValuesStripTrailingWhitespace(@TempDir Path dir) throws IOException {
        Settings settings = Settings.read(fileWith(dir,
                "count=7   \nbig=10000000000  \nshare=0.25  \nflag=true  \nwhen=23:30 \nwhere=data/diary  \n"));

        assertEquals(7, settings.integer("count", 0, ""));
        assertEquals(10_000_000_000L, settings.number("big", 0L, ""));
        assertEquals(0.25, settings.fraction("share", 0.0, ""));
        assertTrue(settings.flag("flag", false, ""));
        assertEquals(java.time.LocalTime.of(23, 30), settings.time("when", "00:00", ""));
        assertEquals(Path.of("data/diary"), settings.path("where", "fallback", ""));
    }

    @Test
    void explicitLoopbackVoiceBaseUrlDoesNotInheritLlmApiKey(@TempDir Path dir) throws IOException {
        Path loopback = fileWith(dir, """
                api_id=1
                api_hash=hash
                phone=+70000000000
                llm_base_url=https://cloud.example/v1/
                llm_model=test-model
                llm_api_key=cloud-secret
                voice_base_url=http://127.0.0.1:8080/v1/
                voice_api_key=
                """);
        Config localConfig = Config.load(loopback);
        assertEquals("", localConfig.voice().apiKey());

        Path inherited = fileWith(dir, """
                api_id=1
                api_hash=hash
                phone=+70000000000
                llm_base_url=https://cloud.example/v1/
                llm_model=test-model
                llm_api_key=cloud-secret
                voice_base_url=
                voice_api_key=
                """);
        Config inheritedConfig = Config.load(inherited);
        assertEquals("cloud-secret", inheritedConfig.voice().apiKey());
    }
}
