package ru.rainedev.raine;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import it.tdlight.jni.TdApi;
import org.junit.jupiter.api.Test;

/** Обновления сообщений TDLib могут прилететь раньше {@link RaineApp#start()}. */
class RaineAppMessageHandlersTest {

    @Test
    void ignoresSendSucceededBeforeTelegramIsReady() {
        TdApi.Message message = new TdApi.Message();
        message.chatId = 100L;
        message.id = 200L;
        TdApi.UpdateMessageSendSucceeded update = new TdApi.UpdateMessageSendSucceeded();
        update.message = message;
        update.oldMessageId = 199L;

        assertDoesNotThrow(() -> RaineApp.onMessageSendSucceeded(null, update));
    }

    @Test
    void ignoresSendSucceededWithNullMessageBeforeTelegramIsReady() {
        TdApi.UpdateMessageSendSucceeded update = new TdApi.UpdateMessageSendSucceeded();
        update.message = null;
        update.oldMessageId = 199L;

        assertDoesNotThrow(() -> RaineApp.onMessageSendSucceeded(null, update));
    }

    @Test
    void ignoresSendFailedWithNullErrorBeforeTelegramIsReady() {
        TdApi.UpdateMessageSendFailed update = new TdApi.UpdateMessageSendFailed();
        update.oldMessageId = 199L;
        update.error = null;

        assertDoesNotThrow(() -> RaineApp.onMessageSendFailed(null, update));
    }

    @Test
    void ignoresSendFailedWithErrorBeforeTelegramIsReady() {
        TdApi.UpdateMessageSendFailed update = new TdApi.UpdateMessageSendFailed();
        update.oldMessageId = 199L;
        update.error = new TdApi.Error(400, "ошибка");

        assertDoesNotThrow(() -> RaineApp.onMessageSendFailed(null, update));
    }

    @Test
    void ignoresMessageEditedBeforeTelegramIsReady() {
        TdApi.UpdateMessageEdited update = new TdApi.UpdateMessageEdited();
        update.chatId = 100L;
        update.messageId = 200L;

        assertDoesNotThrow(() -> RaineApp.onMessageEdited(null, update));
    }

    @Test
    void ignoresMessageInteractionInfoBeforeTelegramIsReady() {
        TdApi.UpdateMessageInteractionInfo update = new TdApi.UpdateMessageInteractionInfo();
        update.chatId = 100L;
        update.messageId = 200L;

        assertDoesNotThrow(() -> RaineApp.onMessageInteractionInfo(null, update));
    }

    @Test
    void ignoresMessageUnreadReactionsBeforeTelegramIsReady() {
        TdApi.UpdateMessageUnreadReactions update = new TdApi.UpdateMessageUnreadReactions();
        update.chatId = 100L;
        update.messageId = 200L;

        assertDoesNotThrow(() -> RaineApp.onMessageUnreadReactions(null, update));
    }
}
