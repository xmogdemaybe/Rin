package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Схлопывает подряд идущие повторяющиеся текстовые сообщения и стикеры одного
 * отправителя в пределах пятиминутного окна, чтобы спам не раздувал контекст.
 */
final class SpamCollapse {

    static final long WINDOW_SECONDS = 300L;

    record Group(TdApi.Message representative, List<TdApi.Message> originals) {
        int count() {
            return originals.size();
        }
    }

    private SpamCollapse() {}

    static List<Group> collapse(List<TdApi.Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<Group> groups = new ArrayList<>();
        List<TdApi.Message> current = new ArrayList<>();
        for (TdApi.Message candidate : messages) {
            if (current.isEmpty()) {
                current.add(candidate);
                continue;
            }
            TdApi.Message first = current.get(0);
            TdApi.Message prev = current.get(current.size() - 1);
            if (canJoin(first, prev, candidate)) {
                current.add(candidate);
            } else {
                groups.add(toGroup(current));
                current = new ArrayList<>();
                current.add(candidate);
            }
        }
        groups.add(toGroup(current));
        return groups;
    }

    private static Group toGroup(List<TdApi.Message> originals) {
        List<TdApi.Message> copy = List.copyOf(originals);
        return new Group(copy.get(copy.size() - 1), copy);
    }

    private static boolean canJoin(TdApi.Message first, TdApi.Message prev, TdApi.Message candidate) {
        if (!isCollapsible(first) || !isCollapsible(candidate)) {
            return false;
        }
        if (!sameSender(first.senderId, candidate.senderId)) {
            return false;
        }
        if (first.isOutgoing != candidate.isOutgoing) {
            return false;
        }
        if (!Objects.equals(first.authorSignature, candidate.authorSignature)) {
            return false;
        }
        if (candidate.date < prev.date || candidate.date < first.date) {
            return false;
        }
        if ((long) candidate.date - first.date > WINDOW_SECONDS) {
            return false;
        }
        if (!sameReplyTo(first.replyTo, candidate.replyTo)) {
            return false;
        }
        return sameContent(first.content, candidate.content);
    }

    private static boolean isCollapsible(TdApi.Message message) {
        if (message == null || senderKey(message.senderId) == 0L) {
            return false;
        }
        if (message.forwardInfo != null || message.editDate != 0 || message.mediaAlbumId != 0) {
            return false;
        }
        if (hasReactions(message) || hasUnreadReactions(message)) {
            return false;
        }
        if (message.replyTo != null && !(message.replyTo instanceof TdApi.MessageReplyToMessage reply && reply.quote == null)) {
            return false;
        }
        return collapsibleContentKey(message.content) != null;
    }

    private static boolean hasReactions(TdApi.Message message) {
        return message.interactionInfo != null
                && message.interactionInfo.reactions != null
                && message.interactionInfo.reactions.reactions != null
                && message.interactionInfo.reactions.reactions.length > 0;
    }

    private static boolean hasUnreadReactions(TdApi.Message message) {
        return message.unreadReactions != null && message.unreadReactions.length > 0;
    }

    private static boolean sameSender(TdApi.MessageSender a, TdApi.MessageSender b) {
        if (a == null || b == null || a.getClass() != b.getClass()) {
            return false;
        }
        long idA = senderKey(a);
        return idA != 0L && idA == senderKey(b);
    }

    private static long senderKey(TdApi.MessageSender sender) {
        return switch (sender) {
            case TdApi.MessageSenderUser user -> user.userId;
            case TdApi.MessageSenderChat chat -> chat.chatId;
            case null, default -> 0L;
        };
    }

    private static boolean sameReplyTo(TdApi.MessageReplyTo a, TdApi.MessageReplyTo b) {
        if (a == null && b == null) {
            return true;
        }
        if (a instanceof TdApi.MessageReplyToMessage ra && b instanceof TdApi.MessageReplyToMessage rb) {
            return ra.quote == null && rb.quote == null
                    && ra.chatId == rb.chatId
                    && ra.messageId == rb.messageId;
        }
        return false;
    }

    private static boolean sameContent(TdApi.MessageContent a, TdApi.MessageContent b) {
        String keyA = collapsibleContentKey(a);
        return keyA != null && keyA.equals(collapsibleContentKey(b));
    }

    private static String collapsibleContentKey(TdApi.MessageContent content) {
        if (content instanceof TdApi.MessageText text) {
            if (text.linkPreview != null || text.text == null || text.text.text == null) {
                return null;
            }
            String normalized = normalizeText(text.text.text);
            return normalized.isEmpty() ? null : "t:" + normalized;
        }
        if (content instanceof TdApi.MessageSticker sticker) {
            if (sticker.sticker == null || sticker.sticker.sticker == null || sticker.sticker.sticker.id == 0) {
                return null;
            }
            return "s:" + sticker.sticker.sticker.id;
        }
        return null;
    }

    private static String normalizeText(String raw) {
        return raw.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
