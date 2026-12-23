package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.tdlight.client.SimpleTelegramClient;
import it.tdlight.jni.TdApi;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.telegram.Lockdown;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;

/**
 * Фактическая доставка в TelegramTools и StickerTools: Tool.Outcome.delivered()
 * возвращается только при подтверждённой отправке, а сбой подтверждения не
 * маскируется под доставку.
 */
class DeliveryOutcomeTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long CHAT = 1L;

    private static Telegram telegram() throws Exception {
        var constructor = Telegram.class.getDeclaredConstructor(
                SimpleTelegramClient.class, String.class, long.class);
        constructor.setAccessible(true);
        return constructor.newInstance(null, "Rin", 1L);
    }

    private static AntiRepeat antiRepeat() {
        return new AntiRepeat(new LlmClient() {
            private int dimension;

            @Override
            public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
                throw new UnsupportedOperationException();
            }

            @Override
            public double[] embedding(String input) {
                double[] vector = new double[16];
                vector[dimension++ % vector.length] = 1.0;
                return vector;
            }
        }, "повтор");
    }

    private static TelegramTools telegramTools(Telegram telegram, TelegramActions actions) {
        return new TelegramTools(telegram, actions, null,
                new Lockdown(Lockdown.Mode.OWNER_ONLY, CHAT, true), antiRepeat());
    }

    private static TdApi.Sticker sticker(long id) {
        TdApi.Sticker s = new TdApi.Sticker();
        s.id = id;
        s.emoji = "🙂";
        s.width = 512;
        s.height = 512;
        s.sticker = new TdApi.File();
        s.sticker.id = 1;
        s.sticker.remote = new TdApi.RemoteFile();
        s.sticker.remote.id = "remote-" + id;
        return s;
    }

    @Test
    void textSendReturningZeroIsNotDelivered() throws Exception {
        Telegram telegram = telegram();
        TelegramActions actions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> "sendMessage".equals(method.getName()) ? 0L : null);
        TelegramTools tools = telegramTools(telegram, actions);

        Tool.Outcome outcome = tools.send(CHAT).callOutcome(
                JSON.createObjectNode().put("text", "привет").put("allow_typos", "false"));

        assertFalse(outcome.replyDelivered());
        assertFalse(outcome.acted());
    }

    @Test
    void textSendWithAsyncFailureIsNotDelivered() throws Exception {
        Telegram telegram = telegram();
        TelegramActions actions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> {
                    if ("sendMessage".equals(method.getName())) {
                        telegram.onSendFailed(-7L, "err");
                        return -7L;
                    }
                    return null;
                });
        TelegramTools tools = telegramTools(telegram, actions);

        Tool.Outcome outcome = tools.send(CHAT).callOutcome(
                JSON.createObjectNode().put("text", "привет").put("allow_typos", "false"));

        assertFalse(outcome.replyDelivered());
        assertFalse(outcome.acted());
    }

    @Test
    void multilineTextPartialAsyncFailureStillReportsDelivered() throws Exception {
        Telegram telegram = telegram();
        AtomicInteger calls = new AtomicInteger();
        TelegramActions actions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> {
                    if ("sendMessage".equals(method.getName())) {
                        if (calls.getAndIncrement() == 0) {
                            telegram.onSendSucceeded(-1L, 101L);
                            return -1L;
                        }
                        telegram.onSendFailed(-2L, "err");
                        return -2L;
                    }
                    return null;
                });
        TelegramTools tools = telegramTools(telegram, actions);

        Tool.Outcome outcome = tools.send(CHAT).callOutcome(
                JSON.createObjectNode().put("text", "a\nb").put("allow_typos", "false"));

        assertTrue(outcome.replyDelivered());
        assertTrue(outcome.output().contains("Part of the message was sent"), outcome.output());
    }

    @Test
    void multilineTextPartialRuntimeFailureStillReportsDelivered() throws Exception {
        Telegram telegram = telegram();
        AtomicInteger calls = new AtomicInteger();
        TelegramActions actions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> {
                    if ("sendMessage".equals(method.getName())) {
                        if (calls.getAndIncrement() == 0) {
                            telegram.onSendSucceeded(-3L, 102L);
                            return -3L;
                        }
                        throw new IllegalStateException("network dropped");
                    }
                    return null;
                });
        TelegramTools tools = telegramTools(telegram, actions);

        Tool.Outcome outcome = tools.send(CHAT).callOutcome(
                JSON.createObjectNode().put("text", "a\nb").put("allow_typos", "false"));

        assertTrue(outcome.replyDelivered());
        assertTrue(outcome.output().contains("Part of the message was sent"), outcome.output());
    }

    @Test
    void photoSendFailureSkipsFollowUpTextAndIsNotDelivered(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("p.jpg"), "pixels");
        Telegram telegram = telegram();
        List<String> followUps = new ArrayList<>();
        TelegramActions actions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "sendPhoto" -> {
                        telegram.onSendFailed(-8L, "err");
                        yield -8L;
                    }
                    case "sendMessage" -> {
                        followUps.add((String) args[1]);
                        yield 1L;
                    }
                    default -> null;
                });
        TelegramTools tools = telegramTools(telegram, actions);
        tools.gallery(dir);

        Tool.Outcome outcome = tools.send(CHAT).callOutcome(
                JSON.createObjectNode().put("text", "a\nb").put("photo_filename", "p.jpg"));

        assertFalse(outcome.replyDelivered());
        assertFalse(outcome.acted());
        assertTrue(followUps.isEmpty(), "при сбое фото хвост текста не отправляется");
    }

    @Test
    void photoDeliveredWithFailedFollowUpStillReportsDelivered(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("p.jpg"), "pixels");
        Telegram telegram = telegram();
        TelegramActions actions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "sendPhoto" -> {
                        telegram.onSendSucceeded(-8L, 150L);
                        yield -8L;
                    }
                    case "sendMessage" -> {
                        telegram.onSendFailed(-9L, "err");
                        yield -9L;
                    }
                    default -> null;
                });
        TelegramTools tools = telegramTools(telegram, actions);
        tools.gallery(dir);

        Tool.Outcome outcome = tools.send(CHAT).callOutcome(
                JSON.createObjectNode().put("text", "a\nb").put("photo_filename", "p.jpg"));

        assertTrue(outcome.replyDelivered());
        assertEquals("Photo sent, but the follow-up text could not be delivered.", outcome.output());
    }

    @Test
    void voiceSendReportsDeliveryOnlyWhenConfirmed(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("v.ogg"), "ogg-audio");

        Telegram failedTelegram = telegram();
        TelegramActions failedActions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> {
                    if ("sendVoice".equals(method.getName())) {
                        failedTelegram.onSendFailed(-9L, "err");
                        return -9L;
                    }
                    return null;
                });
        TelegramTools failedTools = telegramTools(failedTelegram, failedActions);
        failedTools.voice(null, dir, () -> "prompt");

        Tool.Outcome failed = failedTools.send(CHAT).callOutcome(
                JSON.createObjectNode().put("audio_filename", "v.ogg"));
        assertFalse(failed.replyDelivered());
        assertFalse(failed.acted());

        Telegram okTelegram = telegram();
        TelegramActions okActions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> {
                    if ("sendVoice".equals(method.getName())) {
                        okTelegram.onSendSucceeded(-9L, 100L);
                        return -9L;
                    }
                    return null;
                });
        TelegramTools okTools = telegramTools(okTelegram, okActions);
        okTools.voice(null, dir, () -> "prompt");

        Tool.Outcome ok = okTools.send(CHAT).callOutcome(
                JSON.createObjectNode().put("audio_filename", "v.ogg"));
        assertTrue(ok.replyDelivered());
        assertEquals("Voice message sent.", ok.output());
    }

    @Test
    void stickerSendReportsDeliveryOnlyWhenConfirmed() throws Exception {
        long stickerId = 777L;

        Telegram zeroTelegram = telegram();
        zeroTelegram.rememberSticker(sticker(stickerId));
        TelegramActions zeroActions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> "sendSticker".equals(method.getName()) ? 0L : null);
        StickerTools zeroStickers = new StickerTools(zeroTelegram, zeroActions, null);
        zeroStickers.allowedTo(id -> true);

        Tool.Outcome zero = zeroStickers.send(CHAT).callOutcome(
                JSON.createObjectNode().put("sticker_id", String.valueOf(stickerId)));
        assertFalse(zero.replyDelivered());
        assertFalse(zero.acted());

        Telegram failedTelegram = telegram();
        failedTelegram.rememberSticker(sticker(stickerId));
        TelegramActions failedActions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> {
                    if ("sendSticker".equals(method.getName())) {
                        failedTelegram.onSendFailed(-10L, "err");
                        return -10L;
                    }
                    return null;
                });
        StickerTools failedStickers = new StickerTools(failedTelegram, failedActions, null);
        failedStickers.allowedTo(id -> true);

        Tool.Outcome failed = failedStickers.send(CHAT).callOutcome(
                JSON.createObjectNode().put("sticker_id", String.valueOf(stickerId)));
        assertFalse(failed.replyDelivered());
        assertFalse(failed.acted());

        Telegram okTelegram = telegram();
        okTelegram.rememberSticker(sticker(stickerId));
        TelegramActions okActions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> {
                    if ("sendSticker".equals(method.getName())) {
                        okTelegram.onSendSucceeded(-11L, 200L);
                        return -11L;
                    }
                    return null;
                });
        StickerTools okStickers = new StickerTools(okTelegram, okActions, null);
        okStickers.allowedTo(id -> true);

        Tool.Outcome ok = okStickers.send(CHAT).callOutcome(
                JSON.createObjectNode().put("sticker_id", String.valueOf(stickerId)));
        assertEquals("Sticker sent.", ok.output());
        assertTrue(ok.replyDelivered());
    }

    @Test
    void stickerSendRecoversShelfStickerEvictedFromCatalog() throws Exception {
        TdApi.Sticker savedSticker = sticker(9001L);
        TdApi.Sticker poolSticker = sticker(9002L);
        Telegram telegram = telegram();
        telegram.rememberSticker(savedSticker);
        telegram.rememberSticker(poolSticker);

        AtomicInteger seq = new AtomicInteger();
        TelegramActions actions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(), new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> {
                    if ("sendSticker".equals(method.getName())) {
                        int n = seq.incrementAndGet();
                        long tempId = -100L - n;
                        telegram.onSendSucceeded(tempId, 500L + n);
                        return tempId;
                    }
                    return null;
                });
        StickerTools stickers = new StickerTools(telegram, actions, null);
        stickers.allowedTo(id -> true);
        stickers.install(Map.of(), List.of(savedSticker), List.of(poolSticker), "", true, 1L, 1L);

        // Вытесняем оба стикера из ограниченного LRU-кэша StickerCatalog (4096 записей)
        for (int i = 0; i < 4097; i++) {
            telegram.rememberSticker(sticker(10_000L + i));
        }
        assertTrue(telegram.sticker(savedSticker.id).isEmpty(), "saved-стикер должен быть вытеснен из LRU");
        assertTrue(telegram.sticker(poolSticker.id).isEmpty(), "pool-стикер должен быть вытеснен из LRU");

        Tool.Outcome savedOutcome = stickers.send(CHAT).callOutcome(
                JSON.createObjectNode().put("sticker_id", String.valueOf(savedSticker.id)));
        assertTrue(savedOutcome.replyDelivered(), "saved-стикер с полки должен отправиться после вытеснения: "
                + savedOutcome.output());
        assertEquals("Sticker sent.", savedOutcome.output());

        Tool.Outcome poolOutcome = stickers.send(CHAT).callOutcome(
                JSON.createObjectNode().put("sticker_id", String.valueOf(poolSticker.id)));
        assertTrue(poolOutcome.replyDelivered(), "pool-стикер с полки должен отправиться после вытеснения: "
                + poolOutcome.output());
        assertEquals("Sticker sent.", poolOutcome.output());

        Tool.Outcome unknown = stickers.send(CHAT).callOutcome(
                JSON.createObjectNode().put("sticker_id", "999999"));
        assertFalse(unknown.replyDelivered());
        assertTrue(unknown.output().startsWith("You don't have this sticker."), unknown.output());
    }
}
