package ru.rainedev.raine.phone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.tdlight.jni.TdApi;
import java.util.List;
import org.junit.jupiter.api.Test;

class SpamCollapseTest {

    private static final long JOHN = 100L;
    private static final long MARY = 200L;
    private static final int BASE_DATE = 1_780_000_000;

    /** Одинаковый текст с разным регистром и лишними пробелами сворачивается в одну группу. */
    @Test
    void collapsesConsecutiveNormalizedTextWithinWindow() {
        TdApi.Message m1 = text(1L, JOHN, BASE_DATE, "  Привет   МИР ");
        TdApi.Message m2 = text(2L, JOHN, BASE_DATE + 10, "привет мир");
        TdApi.Message m3 = text(3L, JOHN, BASE_DATE + 20, "ПРИВЕТ\t\nмир");

        List<SpamCollapse.Group> groups = SpamCollapse.collapse(List.of(m1, m2, m3));

        assertEquals(1, groups.size());
        assertEquals(3, groups.get(0).count());
        assertEquals(3L, groups.get(0).representative().id);
        assertEquals(List.of(m1, m2, m3), groups.get(0).originals());
    }

    /** Одинаковые стикеры сворачиваются; разные или с нулевым id — нет. */
    @Test
    void collapsesOnlyMatchingNonZeroStickers() {
        TdApi.Message s1 = sticker(1L, JOHN, BASE_DATE, 42);
        TdApi.Message s2 = sticker(2L, JOHN, BASE_DATE + 5, 42);
        TdApi.Message s3 = sticker(3L, JOHN, BASE_DATE + 10, 99);
        TdApi.Message z1 = sticker(4L, JOHN, BASE_DATE + 15, 0);
        TdApi.Message z2 = sticker(5L, JOHN, BASE_DATE + 20, 0);

        List<SpamCollapse.Group> groups = SpamCollapse.collapse(List.of(s1, s2, s3, z1, z2));

        assertEquals(4, groups.size());
        assertEquals(2, groups.get(0).count());
        assertEquals(2L, groups.get(0).representative().id);
        assertEquals(1, groups.get(1).count());
        assertEquals(3L, groups.get(1).representative().id);
        assertEquals(1, groups.get(2).count());
        assertEquals(1, groups.get(3).count());
    }

    /** Граница окна считается от первого сообщения группы: 300 с — вместе, 301 с — новая группа. */
    @Test
    void respectsFiveMinuteWindowFromFirstMessage() {
        TdApi.Message m1 = text(1L, JOHN, BASE_DATE, "ау");
        TdApi.Message m2 = text(2L, JOHN, BASE_DATE + 300, "ау");
        TdApi.Message m3 = text(3L, JOHN, BASE_DATE + 301, "ау");

        List<SpamCollapse.Group> groups = SpamCollapse.collapse(List.of(m1, m2, m3));

        assertEquals(2, groups.size());
        assertEquals(2, groups.get(0).count());
        assertEquals(2L, groups.get(0).representative().id);
        assertEquals(1, groups.get(1).count());
        assertEquals(3L, groups.get(1).representative().id);
    }

    /** Разные отправители, тип отправителя, outgoing и подпись автора не схлопываются. */
    @Test
    void doesNotCollapseDifferentSendersOrFlags() {
        TdApi.Message u1 = text(1L, JOHN, BASE_DATE, "ок");
        TdApi.Message u2 = text(2L, MARY, BASE_DATE + 1, "ок");
        TdApi.Message chatSender = text(3L, JOHN, BASE_DATE + 2, "ок");
        chatSender.senderId = new TdApi.MessageSenderChat(JOHN);
        TdApi.Message outgoing = text(4L, JOHN, BASE_DATE + 3, "ок");
        outgoing.isOutgoing = true;
        TdApi.Message signed = text(5L, JOHN, BASE_DATE + 4, "ок");
        signed.authorSignature = "Админ";

        List<SpamCollapse.Group> groups = SpamCollapse.collapse(List.of(u1, u2, chatSender, outgoing, signed));

        assertEquals(5, groups.size());
    }

    /** Совпадающий reply_to без цитаты схлопывается; разные ответы и цитаты — нет. */
    @Test
    void collapsesOnlyMatchingReplyToWithoutQuote() {
        TdApi.Message r1 = text(1L, JOHN, BASE_DATE, "да");
        r1.replyTo = replyTo(1L, 50L, null);
        TdApi.Message r2 = text(2L, JOHN, BASE_DATE + 5, "да");
        r2.replyTo = replyTo(1L, 50L, null);
        TdApi.Message rDiff = text(3L, JOHN, BASE_DATE + 10, "да");
        rDiff.replyTo = replyTo(1L, 51L, null);
        TdApi.Message rQuote = text(4L, JOHN, BASE_DATE + 15, "да");
        rQuote.replyTo = replyTo(1L, 50L, new TdApi.TextQuote());

        List<SpamCollapse.Group> groups = SpamCollapse.collapse(List.of(r1, r2, rDiff, rQuote));

        assertEquals(3, groups.size());
        assertEquals(2, groups.get(0).count());
        assertEquals(2L, groups.get(0).representative().id);
        assertEquals(1, groups.get(1).count());
        assertEquals(1, groups.get(2).count());
    }

    /** Превью ссылки, пересылка, правка, альбом, реакции и фото запрещают схлопывание. */
    @Test
    void doesNotCollapseSpecialMetadataOrNonCollapsibleContent() {
        TdApi.Message plain = text(1L, JOHN, BASE_DATE, "спам");

        TdApi.Message withPreview = text(2L, JOHN, BASE_DATE + 1, "спам");
        ((TdApi.MessageText) withPreview.content).linkPreview = new TdApi.LinkPreview();

        TdApi.Message forwarded = text(3L, JOHN, BASE_DATE + 2, "спам");
        forwarded.forwardInfo = new TdApi.MessageForwardInfo();

        TdApi.Message edited = text(4L, JOHN, BASE_DATE + 3, "спам");
        edited.editDate = BASE_DATE + 4;

        TdApi.Message album = text(5L, JOHN, BASE_DATE + 5, "спам");
        album.mediaAlbumId = 777L;

        TdApi.Message withReaction = text(6L, JOHN, BASE_DATE + 6, "спам");
        withReaction.interactionInfo = new TdApi.MessageInteractionInfo();
        withReaction.interactionInfo.reactions = new TdApi.MessageReactions();
        withReaction.interactionInfo.reactions.reactions = new TdApi.MessageReaction[] {new TdApi.MessageReaction()};

        TdApi.Message withUnreadReaction = text(7L, JOHN, BASE_DATE + 7, "спам");
        withUnreadReaction.unreadReactions = new TdApi.UnreadReaction[] {new TdApi.UnreadReaction()};

        TdApi.Message photo1 = message(8L, JOHN, BASE_DATE + 8, new TdApi.MessagePhoto());
        TdApi.Message photo2 = message(9L, JOHN, BASE_DATE + 9, new TdApi.MessagePhoto());

        List<SpamCollapse.Group> groups = SpamCollapse.collapse(List.of(
                plain, withPreview, forwarded, edited, album, withReaction, withUnreadReaction, photo1, photo2));

        assertEquals(9, groups.size());
        assertTrue(groups.stream().allMatch(group -> group.count() == 1));
    }

    /** Пустые или состоящие из одних пробелов тексты не схлопываются. */
    @Test
    void doesNotCollapseBlankMessages() {
        TdApi.Message b1 = text(1L, JOHN, BASE_DATE, "   ");
        TdApi.Message b2 = text(2L, JOHN, BASE_DATE + 1, "\t\n");

        List<SpamCollapse.Group> groups = SpamCollapse.collapse(List.of(b1, b2));

        assertEquals(2, groups.size());
    }

    private static TdApi.MessageReplyToMessage replyTo(long chatId, long messageId, TdApi.TextQuote quote) {
        TdApi.MessageReplyToMessage reply = new TdApi.MessageReplyToMessage();
        reply.chatId = chatId;
        reply.messageId = messageId;
        reply.quote = quote;
        return reply;
    }

    private static TdApi.Message sticker(long id, long senderId, int date, int fileId) {
        TdApi.Sticker sticker = new TdApi.Sticker();
        sticker.sticker = new TdApi.File();
        sticker.sticker.id = fileId;
        return message(id, senderId, date, new TdApi.MessageSticker(sticker, false));
    }

    private static TdApi.Message text(long id, long senderId, int date, String body) {
        return message(id, senderId, date, new TdApi.MessageText(new TdApi.FormattedText(body, new TdApi.TextEntity[0]), null, null));
    }

    private static TdApi.Message message(long id, long senderId, int date, TdApi.MessageContent content) {
        TdApi.Message message = new TdApi.Message();
        message.id = id;
        message.chatId = 1L;
        message.date = date;
        message.senderId = new TdApi.MessageSenderUser(senderId);
        message.content = content;
        return message;
    }
}
