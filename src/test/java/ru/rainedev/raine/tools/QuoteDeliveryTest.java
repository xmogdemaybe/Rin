package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.tdlight.jni.TdApi;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.RepeatRejectedException;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.telegram.Lockdown;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;
import ru.rainedev.raine.telegram.TestTelegram;

/**
 * Поведение дедупликации цитат в {@link MessageTools}: lastQuoted фиксируется
 * только после подтверждённой доставки первой текстовой части и не портится
 * отказами, неудачными отправками, фото или голосовыми.
 */
class QuoteDeliveryTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long CHAT = 10L;
    private static final long QUOTE_M = 42L;
    private static final long QUOTE_OTHER = 99L;

    private static final Config.Behaviour DEFAULT_BEHAVIOUR =
            new Config.Behaviour(20, false, false, false, false, 0.0, 2);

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

    private static TdApi.Message message(long id) {
        TdApi.Message m = new TdApi.Message();
        m.id = id;
        m.chatId = CHAT;
        return m;
    }

    private static LongFunction<Optional<TdApi.Message>> lookupOf(Set<Long> existing) {
        return id -> existing.contains(id) ? Optional.of(message(id)) : Optional.empty();
    }

    private static MessageTools messageTools(Telegram telegram, TelegramActions actions, Path dir) {
        return new MessageTools(
                telegram,
                actions,
                null,
                new Lockdown(Lockdown.Mode.OWNER_ONLY, CHAT, true),
                antiRepeat(),
                new TypingRhythm(new Random(0)),
                new Random(0),
                () -> DEFAULT_BEHAVIOUR,
                () -> CHAT,
                () -> dir,
                () -> dir,
                () -> false,
                () -> false);
    }

    private static TelegramActions recordingActions(
            List<Long> recordedQuotes,
            LongFunction<Long> onSendMessage) {
        return (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(),
                new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "sendMessage" -> {
                        recordedQuotes.add((Long) args[2]);
                        yield onSendMessage.apply(recordedQuotes.size());
                    }
                    case "sendPhoto", "sendVoice" -> -500L;
                    default -> null;
                });
    }

    @Test
    void multilineSendQuotesOnlyFirstPartAndDeduplicatesNextSend(@TempDir Path dir) {
        Telegram telegram = TestTelegram.stub(1L);
        List<Long> quotes = new ArrayList<>();
        AtomicLong seq = new AtomicLong();
        TelegramActions actions = recordingActions(quotes, n -> {
            long temp = -seq.incrementAndGet();
            telegram.onSendSucceeded(temp, 100L + seq.get());
            return temp;
        });
        Tool send = messageTools(telegram, actions, dir).send(CHAT, lookupOf(Set.of(QUOTE_M)));

        Tool.Outcome first = send.callOutcome(JSON.createObjectNode()
                .put("text", "a\nb")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M)));
        Tool.Outcome second = send.callOutcome(JSON.createObjectNode()
                .put("text", "c")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M)));

        assertTrue(first.replyDelivered());
        assertTrue(second.replyDelivered());
        assertEquals(List.of(QUOTE_M), quotes.subList(0, 1));
        assertNull(quotes.get(1), "вторая строка многострочного сообщения идёт без цитаты");
        assertNull(quotes.get(2), "повторная цитата того же сообщения должна быть снята");
    }

    @Test
    void missingOrWrongChatQuoteReturnsRejectionWithoutPoisoningLastQuoted(@TempDir Path dir) {
        Telegram telegram = TestTelegram.stub(1L);
        List<Long> quotes = new ArrayList<>();
        AtomicLong seq = new AtomicLong();
        Set<Long> existing = new HashSet<>(Set.of(QUOTE_M));
        TelegramActions actions = recordingActions(quotes, n -> {
            long temp = -seq.incrementAndGet();
            telegram.onSendSucceeded(temp, 200L + seq.get());
            return temp;
        });
        Tool send = messageTools(telegram, actions, dir).send(CHAT, lookupOf(existing));

        // Сначала успешно цитируем QUOTE_M — он должен остаться в lastQuoted
        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("text", "1")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M))).replyDelivered());

        // Затем пытаемся процитировать несуществующее / чужое QUOTE_OTHER
        Tool.Outcome rejected = send.callOutcome(JSON.createObjectNode()
                .put("text", "2")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_OTHER)));
        assertFalse(rejected.replyDelivered());
        assertTrue(rejected.output().contains("not from this chat"), rejected.output());

        // Предыдущая цитата QUOTE_M всё ещё дедуплицируется
        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("text", "3")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M))).replyDelivered());
        assertNull(quotes.get(1), "отклонённая чужая цитата не должна сбрасывать lastQuoted");

        // Если QUOTE_OTHER позже появится в чате, он не должен быть отравлен прежним отказом
        existing.add(QUOTE_OTHER);
        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("text", "4")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_OTHER))).replyDelivered());
        assertEquals(QUOTE_OTHER, quotes.get(2), "отклонённая цитата не должна попадать в lastQuoted");
    }

    @Test
    void failedSendReturningZeroDoesNotRecordLastQuoted(@TempDir Path dir) {
        Telegram telegram = TestTelegram.stub(1L);
        List<Long> quotes = new ArrayList<>();
        AtomicInteger attempt = new AtomicInteger();
        TelegramActions actions = recordingActions(quotes, n -> {
            if (attempt.getAndIncrement() == 0) {
                return 0L;
            }
            telegram.onSendSucceeded(-1L, 301L);
            return -1L;
        });
        Tool send = messageTools(telegram, actions, dir).send(CHAT, lookupOf(Set.of(QUOTE_M)));

        Tool.Outcome first = send.callOutcome(JSON.createObjectNode()
                .put("text", "1")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M)));
        Tool.Outcome retry = send.callOutcome(JSON.createObjectNode()
                .put("text", "2")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M)));

        assertFalse(first.replyDelivered());
        assertTrue(retry.replyDelivered());
        assertEquals(QUOTE_M, quotes.get(0));
        assertEquals(QUOTE_M, quotes.get(1), "после возврата 0 повтор должен сохранить цитату");
    }

    @Test
    void asyncDeliveryFailureDoesNotRecordLastQuoted(@TempDir Path dir) {
        Telegram telegram = TestTelegram.stub(1L);
        List<Long> quotes = new ArrayList<>();
        AtomicInteger attempt = new AtomicInteger();
        TelegramActions actions = recordingActions(quotes, n -> {
            if (attempt.getAndIncrement() == 0) {
                telegram.onSendFailed(-10L, "err");
                return -10L;
            }
            telegram.onSendSucceeded(-11L, 302L);
            return -11L;
        });
        Tool send = messageTools(telegram, actions, dir).send(CHAT, lookupOf(Set.of(QUOTE_M)));

        Tool.Outcome first = send.callOutcome(JSON.createObjectNode()
                .put("text", "1")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M)));
        Tool.Outcome retry = send.callOutcome(JSON.createObjectNode()
                .put("text", "2")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M)));

        assertFalse(first.replyDelivered());
        assertTrue(retry.replyDelivered());
        assertEquals(QUOTE_M, quotes.get(0));
        assertEquals(QUOTE_M, quotes.get(1), "после async-сбоя повтор должен сохранить цитату");
    }

    @Test
    void runtimeExceptionDoesNotRecordLastQuoted(@TempDir Path dir) {
        Telegram telegram = TestTelegram.stub(1L);
        List<Long> quotes = new ArrayList<>();
        AtomicInteger attempt = new AtomicInteger();
        TelegramActions actions = recordingActions(quotes, n -> {
            if (attempt.getAndIncrement() == 0) {
                throw new IllegalStateException("read only");
            }
            telegram.onSendSucceeded(-12L, 303L);
            return -12L;
        });
        Tool send = messageTools(telegram, actions, dir).send(CHAT, lookupOf(Set.of(QUOTE_M)));

        assertThrows(IllegalStateException.class, () -> send.callOutcome(JSON.createObjectNode()
                .put("text", "1")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M))));

        Tool.Outcome retry = send.callOutcome(JSON.createObjectNode()
                .put("text", "2")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M)));

        assertTrue(retry.replyDelivered());
        assertEquals(QUOTE_M, quotes.get(0));
        assertEquals(QUOTE_M, quotes.get(1), "после исключения повтор должен сохранить цитату");
    }

    @Test
    void repeatRejectionDoesNotRecordLastQuoted(@TempDir Path dir) {
        Telegram telegram = TestTelegram.stub(1L);
        List<Long> quotes = new ArrayList<>();
        AtomicLong seq = new AtomicLong();
        TelegramActions actions = recordingActions(quotes, n -> {
            long temp = -seq.incrementAndGet();
            telegram.onSendSucceeded(temp, 304L + seq.get());
            return temp;
        });
        Tool send = messageTools(telegram, actions, dir).send(CHAT, lookupOf(Set.of(QUOTE_M)));

        // Первое сообщение без цитаты попадает в историю antiRepeat
        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("text", "дубль")
                .put("allow_typos", "false")).replyDelivered());

        // Повтор того же текста с цитатой QUOTE_M отклоняется AntiRepeat
        assertThrows(RepeatRejectedException.class, () -> send.callOutcome(JSON.createObjectNode()
                .put("text", "дубль")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M))));

        // Новый текст с той же цитатой QUOTE_M должен отправить цитату
        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("text", "новое")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M))).replyDelivered());

        assertNull(quotes.get(0));
        assertEquals(QUOTE_M, quotes.get(1), "после RepeatRejectedException цитата должна сохраниться");
    }

    @Test
    void emptyTextAfterKaomojiStripDoesNotRecordLastQuoted(@TempDir Path dir) {
        Telegram telegram = TestTelegram.stub(1L);
        List<Long> quotes = new ArrayList<>();
        AtomicLong seq = new AtomicLong();
        TelegramActions actions = recordingActions(quotes, n -> {
            long temp = -seq.incrementAndGet();
            telegram.onSendSucceeded(temp, 305L + seq.get());
            return temp;
        });
        Tool send = messageTools(telegram, actions, dir).send(CHAT, lookupOf(Set.of(QUOTE_M)));

        // Первое сообщение с лицом проходит и сбрасывает счётчик (kaomojiEvery = 2)
        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("text", "а :3")
                .put("allow_typos", "false")).replyDelivered());

        // Второе состоит только из лица и срезается до пустого — не должно писать QUOTE_M
        Tool.Outcome stripped = send.callOutcome(JSON.createObjectNode()
                .put("text", ":3")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M)));
        assertFalse(stripped.replyDelivered());
        assertTrue(stripped.output().contains("Nothing was sent"), stripped.output());

        // Следующее обычное сообщение с QUOTE_M всё ещё должно цитировать QUOTE_M
        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("text", "б")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M))).replyDelivered());

        assertNull(quotes.get(0));
        assertEquals(QUOTE_M, quotes.get(1), "после пустого текста от срезки каомодзи цитата должна сохраниться");
    }

    @Test
    void photoAndVoiceDoNotMutateLastQuoted(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("p.jpg"), "pixels");
        Files.writeString(dir.resolve("v.ogg"), "ogg");
        Telegram telegram = TestTelegram.stub(1L);
        List<Long> quotes = new ArrayList<>();
        AtomicLong seq = new AtomicLong();
        TelegramActions actions = (TelegramActions) Proxy.newProxyInstance(
                TelegramActions.class.getClassLoader(),
                new Class<?>[] {TelegramActions.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "sendPhoto", "sendVoice" -> {
                        long temp = -seq.incrementAndGet();
                        telegram.onSendSucceeded(temp, 400L + seq.get());
                        yield temp;
                    }
                    case "sendMessage" -> {
                        quotes.add((Long) args[2]);
                        long temp = -seq.incrementAndGet();
                        telegram.onSendSucceeded(temp, 400L + seq.get());
                        yield temp;
                    }
                    default -> null;
                });
        Tool send = messageTools(telegram, actions, dir).send(CHAT, lookupOf(Set.of(QUOTE_M)));

        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("photo_filename", "p.jpg")
                .put("reply_to_message_id", String.valueOf(QUOTE_M))).replyDelivered());
        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("audio_filename", "v.ogg")
                .put("reply_to_message_id", String.valueOf(QUOTE_M))).replyDelivered());
        assertTrue(send.callOutcome(JSON.createObjectNode()
                .put("text", "текст")
                .put("allow_typos", "false")
                .put("reply_to_message_id", String.valueOf(QUOTE_M))).replyDelivered());

        assertEquals(List.of(QUOTE_M), quotes, "фото и голосовое не должны помечать QUOTE_M использованным");
    }
}
