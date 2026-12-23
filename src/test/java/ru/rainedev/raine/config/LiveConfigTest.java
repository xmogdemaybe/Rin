package ru.rainedev.raine.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LiveConfigTest {

    private static final String MINIMAL = """
            api_id=1
            api_hash=hash
            phone=+70000000000
            owner_id=1
            llm_base_url=http://example
            llm_model=model
            llm_api_key=key
            """;

    private static Path configIn(Path dir, String extra) throws IOException {
        Path file = dir.resolve("config.properties");
        Files.writeString(file, MINIMAL + extra);
        return file;
    }

    @Test
    void editedSettingIsPickedUpWithoutRestart(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "randomly_go_sleep=true\n");
        List<Boolean> applied = new ArrayList<>();
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            live.onChange(fresh -> applied.add(fresh.behaviour().dayNaps()));
            assertEquals(List.of(true), applied, "настройки применяются сразу при подключении");

            Files.writeString(file, Files.readString(file).replace("randomly_go_sleep=true",
                    "randomly_go_sleep=false"));
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertTrue(live.checkOnce(), "правка должна заметиться");
            assertEquals(List.of(true, false), applied);
            assertFalse(live.current().behaviour().dayNaps());
        }
    }

    @Test
    void kaomojiCooldownIsReadAndPickedUpOnTheFly(@TempDir Path dir) throws IOException {
        // лицо в каждой реплике лечится настройкой, а не пересборкой бота
        assertEquals(4, Config.load(configIn(dir, "")).behaviour().kaomojiEvery(),
                "без ключа в файле кулдаун остаётся по умолчанию");

        Path file = configIn(dir, "kaomoji_every=7\n");
        List<Integer> applied = new ArrayList<>();
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            live.onChange(fresh -> applied.add(fresh.behaviour().kaomojiEvery()));
            assertEquals(List.of(7), applied);

            Files.writeString(file, Files.readString(file).replace("kaomoji_every=7", "kaomoji_every=2"));
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertTrue(live.checkOnce());
            assertEquals(List.of(7, 2), applied);
        }
    }

    /**
     * Полосу «сколько она смотрит на экран» правят именно тогда, когда скорость
     * ответа не понравилась, — посреди живого разговора. Цифра паузы, ради которой
     * нужно поднимать бота заново, этой правки не стоит.
     */
    @Test
    void attentionDelaysAreFixedWithoutARestart(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "notice_delay_other_min_seconds=10\nnotice_delay_other_max_seconds=40\n");
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            Files.writeString(file, Files.readString(file).replace("notice_delay_other_max_seconds=40",
                    "notice_delay_other_max_seconds=90"));
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertTrue(live.checkOnce());
            assertEquals(90, live.current().noticeDelayOtherMaxSeconds(), "новая полоса подхвачена на ходу");
            assertTrue(live.restartRequired().isEmpty(),
                    "смена паузы не должна требовать перезапуска: " + live.restartRequired());
        }
    }

    @Test
    void providerRoutingRequiresRestart(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "");
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            Files.writeString(file, Files.readString(file) + "llm_provider_only=polza\n");
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertTrue(live.checkOnce());
            assertTrue(live.restartRequired().contains("llm"),
                    "роутинг читается при создании клиента: " + live.restartRequired());
        }
    }

    @Test
    void hearingModelDefaultsBlankAndTrimsOverride(@TempDir Path dir) throws IOException {
        assertEquals("", Config.load(configIn(dir, "")).hearing().model(),
                "пустой ключ означает основную llm_model");
        assertEquals("audio-model",
                Config.load(configIn(dir, "hearing_model= audio-model \n")).hearing().model(),
                "пробелы вокруг модели снимаются");
    }

    @Test
    void untouchedFileChangesNothing(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "");
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            assertFalse(live.checkOnce(), "файл не трогали — перечитывать нечего");
        }
    }

    @Test
    void brokenFileLeavesPreviousSettingsInPlace(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "");
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            String before = live.current().llm().model();

            // остановиться из-за опечатки посреди разговора — худшее, что можно сделать
            Files.writeString(file, "api_id=1\n");
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertFalse(live.checkOnce());
            assertEquals(before, live.current().llm().model());
        }
    }

    @Test
    void endpointAddressesRequireRestart(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "");
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            Files.writeString(file, Files.readString(file)
                    + "embedding_base_url=http://embedding.example/v1\n"
                    + "vision_base_url=http://vision.example/v1\n");
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertTrue(live.checkOnce());
            assertTrue(live.restartRequired().containsAll(List.of("vision", "embeddingBaseUrl")),
                    "адреса сервисов читаются при создании клиента: " + live.restartRequired());
        }
    }

    @Test
    void spontaneityChanceDefaultsAndAcceptsBoundaries(@TempDir Path dir) throws IOException {
        assertEquals(0.5, Config.load(configIn(dir, "")).spontaneityChance());
        for (String raw : List.of("0.0", "0.5", "1.0")) {
            assertEquals(Double.parseDouble(raw),
                    Config.load(configIn(dir, "spontaneity_chance=" + raw + "\n")).spontaneityChance());
        }
        Config negativeZero = Config.load(configIn(dir, "spontaneity_chance=-0.0\n"));
        assertEquals(0L, Double.doubleToRawLongBits(negativeZero.spontaneityChance()));
    }

    @Test
    void spontaneityChanceRejectsInvalidValues(@TempDir Path dir) throws IOException {
        for (String raw : List.of("-0.01", "1.01")) {
            Path file = configIn(dir, "spontaneity_chance=" + raw + "\n");
            assertThrows(IllegalArgumentException.class, () -> Config.load(file), raw);
        }
        for (String raw : List.of("NaN", "Infinity")) {
            Path file = configIn(dir, "spontaneity_chance=" + raw + "\n");
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> Config.load(file), raw);
            assertTrue(failure.getMessage().contains("spontaneity_chance"), failure.getMessage());
        }
    }

    @Test
    void channelImpulseChanceRejectsNonFiniteValues(@TempDir Path dir) throws IOException {
        for (String raw : List.of("NaN", "Infinity")) {
            Path file = configIn(dir, "channel_impulse_chance=" + raw + "\n");
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> Config.load(file), raw);
            assertTrue(failure.getMessage().contains("channel_impulse_chance"), failure.getMessage());
        }
    }

    @Test
    void impulseChancesArePickedUpWithoutRestart(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "spontaneity_chance=0.5\nchannel_impulse_chance=0.25\n");
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            Files.writeString(file, Files.readString(file)
                    .replace("spontaneity_chance=0.5", "spontaneity_chance=0.8")
                    .replace("channel_impulse_chance=0.25", "channel_impulse_chance=0.5"));
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertTrue(live.checkOnce());
            assertEquals(0.8, live.current().spontaneityChance());
            assertEquals(0.5, live.current().channelPost().chance());
            assertTrue(live.restartRequired().isEmpty(), live.restartRequired().toString());
        }
    }

    @Test
    void invalidSpontaneityChanceLeavesLiveSettingsUntouched(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "spontaneity_chance=0.5\n");
        String valid = Files.readString(file);
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            for (String raw : List.of("1.5", "NaN")) {
                Files.writeString(file, valid.replace("spontaneity_chance=0.5",
                        "spontaneity_chance=" + raw));
                Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                        System.currentTimeMillis() + 2000));

                assertFalse(live.checkOnce(), raw);
                assertEquals(0.5, live.current().spontaneityChance(), raw);
            }
        }
    }

    @Test
    void channelPostCooldownIsPickedUpOnTheFlyAndRejectsNegative(@TempDir Path dir) throws IOException {
        assertEquals(300, Config.load(configIn(dir, "")).channelPostCooldownSeconds(),
                "по умолчанию пауза 300 секунд");
        assertEquals(0, Config.load(configIn(dir, "channel_post_cooldown_seconds=0\n")).channelPostCooldownSeconds(),
                "ноль отключает паузу");
        assertThrows(IllegalStateException.class,
                () -> Config.load(configIn(dir, "channel_post_cooldown_seconds=-1\n")));

        Path file = configIn(dir, "channel_post_cooldown_seconds=300\n");
        String initial = Files.readString(file);
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            Files.writeString(file, initial.replace("channel_post_cooldown_seconds=300",
                    "channel_post_cooldown_seconds=45"));
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertTrue(live.checkOnce());
            assertEquals(45, live.current().channelPostCooldownSeconds());
            assertTrue(live.restartRequired().isEmpty(), live.restartRequired().toString());

            Files.writeString(file, initial.replace("channel_post_cooldown_seconds=300",
                    "channel_post_cooldown_seconds=-5"));
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 4000));

            assertFalse(live.checkOnce());
            assertEquals(45, live.current().channelPostCooldownSeconds(),
                    "отрицательное значение не должно ломать прежние настройки");
        }
    }
}
