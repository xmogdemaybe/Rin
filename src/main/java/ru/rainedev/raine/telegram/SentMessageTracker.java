package ru.rainedev.raine.telegram;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class SentMessageTracker {

    private static final Logger log = LoggerFactory.getLogger(SentMessageTracker.class);

    /**
     * Отправленное сообщение сначала получает временный номер, и только потом
     * Telegram присылает настоящий. Если отдать модели временный, она не сможет
     * ни поправить свою же реплику, ни удалить её: правка уйдёт в никуда.
     */
    private final Map<Long, java.util.concurrent.CompletableFuture<Long>> pendingSends = new ConcurrentHashMap<>();

    /** Больше половины тысячи неподтверждённых отправок не бывает; это потолок на случай сбоя. */
    private static final int PENDING_SENDS_CAP = 500;

    private record SentMessage(long chatId, long messageId) {}

    private static final int SENT_MESSAGES_CAP = 512;

    private final java.util.LinkedHashSet<SentMessage> sentMessages = new java.util.LinkedHashSet<>();

    void rememberSent(long chatId, long messageId) {
        if (chatId == 0 || messageId == 0) {
            return;
        }
        SentMessage entry = new SentMessage(chatId, messageId);
        synchronized (sentMessages) {
            sentMessages.remove(entry);
            sentMessages.add(entry);
            while (sentMessages.size() > SENT_MESSAGES_CAP) {
                var it = sentMessages.iterator();
                it.next();
                it.remove();
            }
        }
    }

    boolean wasSentByMe(long chatId, long messageId) {
        if (chatId == 0 || messageId == 0) {
            return false;
        }
        synchronized (sentMessages) {
            return sentMessages.contains(new SentMessage(chatId, messageId));
        }
    }

    void onSendSucceeded(long temporaryId, long finalId) {
        note(temporaryId, finalId);
    }

    void onSendSucceeded(long chatId, long temporaryId, long finalId) {
        rememberSent(chatId, temporaryId);
        rememberSent(chatId, finalId);
        note(temporaryId, finalId);
    }

    /** Отправка не удалась — знать об этом важнее, чем молча идти дальше. */
    void onSendFailed(long temporaryId, String reason) {
        log.warn("Сообщение не отправилось: {}", ru.rainedev.raine.core.ErrorNote.of(reason));
        note(temporaryId, 0L);
    }

    /**
     * Подтверждение приходит и тогда, когда настоящий номер никому не нужен, —
     * запись тогда создаётся здесь и никем не забирается. Без чистки за неделю
     * такая колода росла бы по числу отправленных сообщений.
     */
    private void note(long temporaryId, long finalId) {
        pendingSends.computeIfAbsent(temporaryId, id -> new java.util.concurrent.CompletableFuture<>())
                .complete(finalId);
        if (pendingSends.size() > PENDING_SENDS_CAP) {
            pendingSends.entrySet().removeIf(entry -> entry.getValue().isDone());
        }
    }

    /**
     * Ждёт настоящий номер недолго: если Telegram молчит, отдаём тот, что есть, —
     * ход важнее точности номера.
     *
     * @return настоящий номер, 0 при неудачной отправке или временный, если не дождались
     */
    long confirmedId(long temporaryId) {
        var pending = pendingSends.computeIfAbsent(temporaryId, id -> new java.util.concurrent.CompletableFuture<>());
        try {
            return pending.get(SEND_CONFIRMATION_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            log.debug("Telegram не подтвердил отправку {} — беру временный номер", temporaryId);
            return temporaryId;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return temporaryId;
        } catch (java.util.concurrent.ExecutionException e) {
            return temporaryId;
        } finally {
            pendingSends.remove(temporaryId);
        }
    }

    private static final int SEND_CONFIRMATION_SECONDS = 5;
}
