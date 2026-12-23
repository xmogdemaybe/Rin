package ru.rainedev.raine.tools;

import it.tdlight.jni.TdApi;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongPredicate;
import ru.rainedev.raine.phone.ChatKind;
import ru.rainedev.raine.telegram.Lockdown;

final class ToolHelpers {

    private ToolHelpers() {
    }

    /** Признак контакта подставляется: инструмент учат без клиента Telegram. */
    static boolean allowed(TdApi.Chat chat, Lockdown lockdown, LongPredicate contacts) {
        long userId = chat.type instanceof TdApi.ChatTypePrivate priv ? priv.userId : 0;
        // признак контакта спрашивается лениво: в режимах NONE и OWNER_ONLY он
        // всё равно не читается, а каждый вопрос — отдельный запрос к Telegram
        return lockdown.allows(chat, () -> userId != 0 && contacts.test(userId));
    }

    /** Тип важен: с человеком можно заговорить, а в канал не напишешь. */
    static String kindOf(TdApi.Chat chat) {
        return switch (ChatKind.of(chat)) {
            case DM -> "person";
            case GROUP -> "group";
            case CHANNEL -> "channel";
        };
    }

    static long senderOf(TdApi.Message message) {
        return message.senderId instanceof TdApi.MessageSenderUser user ? user.userId : 0;
    }

    /** Длительность нужна Telegram, иначе полоска голосового показывает ноль. */
    static int secondsOf(Path ogg) {
        try {
            // 24 кбит/с — тот битрейт, с которым мы кодируем
            return Math.max(1, (int) (Files.size(ogg) * 8 / 24_000));
        } catch (IOException e) {
            return 1;
        }
    }

    /**
     * Имя файла приходит от модели, а значит может прийти что угодно. Без этой
     * проверки «../../» в имени вывел бы за пределы галереи — к любому файлу
     * на диске. Двоеточие режет ту же дорогу на Windows: «C:photo.png» — путь,
     * и ни точек, ни косых черт в нём нет. Видно пакету: проверять это имя
     * учатся без Telegram.
     */
    static boolean isPlainFilename(String name) {
        return !name.isEmpty()
                && !name.contains("/")
                && !name.contains("\\")
                && !name.contains("..")
                && !name.contains(":");
    }

    /**
     * Файл из папки, где ему положено лежать, или null: имя могло развернуться
     * наружу уже после проверки. Проверки имени одной мало — поэтому смотрим ещё
     * и на сам путь, и на то, что по нему действительно файл, а не каталог.
     */
    static Path fileInside(Path folder, String name) {
        Path root = folder.normalize();
        Path file = root.resolve(name).normalize();
        if (!file.startsWith(root)) {
            return null;
        }
        return Files.isRegularFile(file) ? file : null;
    }
}
