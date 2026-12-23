package ru.rainedev.raine;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Goodnights;
import ru.rainedev.raine.core.Notification;
import ru.rainedev.raine.core.NotificationLoop;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.memory.CharacterGrowth;
import ru.rainedev.raine.memory.TrustLedger;
import ru.rainedev.raine.memory.WorkingMemory;
import ru.rainedev.raine.tools.TelegramTools;
import ru.rainedev.raine.vision.Vision;

/** Внутренние уведомления в цикл: готовые снимки, приветствия и переполнение файлов памяти. */
final class OwnerReports {

    private static final Logger log = LoggerFactory.getLogger(OwnerReports.class);

    private final Config config;
    private final Supplier<Toolbox> newToolbox;
    private final TelegramTools tools;
    private final Vision vision;
    private final Supplier<NotificationLoop> loop;
    private final Supplier<Goodnights> goodnights;

    OwnerReports(Config config,
                 Supplier<Toolbox> newToolbox,
                 TelegramTools tools,
                 Vision vision,
                 Supplier<NotificationLoop> loop,
                 Supplier<Goodnights> goodnights) {
        this.config = config;
        this.newToolbox = newToolbox;
        this.tools = tools;
        this.vision = vision;
        this.loop = loop;
        this.goodnights = goodnights;
    }

    /**
     * Снимок готовится в фоне, поэтому о нём сообщают уведомлением — так же,
     * как о пришедшем сообщении. Иначе результат некуда было бы деть: ход,
     * в котором она начала съёмку, давно закончился.
     */
    void onPhotoOutcome(long chatId, boolean ready, String message) {
        String text = ready
                ? ("Your photo is ready.\n\n%s\nFilename: %s\n\nOpen the chat and send it with "
                   + "send_telegram_message if you like it, or take another one. Mention the filename "
                   + "in your diary — you may want to reuse the photo later.")
                        .formatted(lookAtOwnPhoto(message), message)
                : "Your photo did not work out: " + message + ". You can try again or let it go.";

        Toolbox available = newToolbox.get();
        available.add(tools.open(chatId));
        loop.get().submit(new Notification(text, available, true).from(chatId));
        log.info("Уведомление о снимке поставлено в очередь");
    }

    /**
     * Собственный снимок она сначала разглядывает, а потом решает, отправлять ли.
     * Без описания выбор делается вслепую: «файл готов» — и всё.
     */
    private String lookAtOwnPhoto(String fileName) {
        if (vision == null) {
            return "";
        }
        try {
            NotificationLoop currentLoop = loop.get();
            return vision.describe(config.camera().gallery().resolve(fileName),
                    Vision.Kind.PHOTO, currentLoop == null ? List.of() : currentLoop.context());
        } catch (RuntimeException e) {
            log.debug("Свой снимок не разглядеть: {}", e.getMessage());
            return "";
        }
    }

    /**
     * Ложится спать: кому близко — тем пара тихих слов перед сном. Порыв идёт
     * по обычной механике: чат открывается сам, а что сказать — решает она.
     */
    void goodnightsAtBedtime() {
        greetCloseOnes(goodnights.get().drawForNight(), Goodnights.Kind.NIGHT, OwnerReports::goodnightPrompt);
    }

    /** Проснулась сама, ко времени: те же близкие слышат первые слова с утра. */
    void goodnightsAtMorning() {
        greetCloseOnes(goodnights.get().drawForMorning(), Goodnights.Kind.MORNING, OwnerReports::morningPrompt);
    }

    /** Вечер и утро отличаются только книгой пауз и подсказкой — ход один на двоих. */
    private void greetCloseOnes(List<Goodnights.Receiver> receivers,
                                Goodnights.Kind kind,
                                Function<Goodnights.Receiver, String> prompt) {
        for (Goodnights.Receiver receiver : receivers) {
            Toolbox available = newToolbox.get();
            available.add(tools.open(receiver.id()));
            loop.get().submit(new Notification(prompt.apply(receiver), available, true)
                    .about(receiver.id()).from(receiver.id()).asGreeting(kind));
        }
    }

    /**
     * Файл нажитого упёрся в лимит: об этом слышит владелец, а не только журнал.
     * Один раз на случай — дальше файл разбирают руками.
     */
    void tellOwnerAboutGrowth(long lines) {
        long ownerId = config.ownerId();
        if (ownerId <= 0) {
            return;
        }
        Toolbox available = newToolbox.get();
        available.add(tools.open(ownerId));
        loop.get().submit(new Notification(("Your prompts/character_growth.md reached its %d-line limit, so "
                + "tonight's growth pass wrote nothing: the draft had %d lines. Open the chat with your "
                + "person (id %d) and say plainly, in one short message, that the file is full and needs "
                + "trimming by hand. Then call #wait.").formatted(
                        CharacterGrowth.MAX_LINES, lines, ownerId), available, true).from(ownerId).fromCode());
    }

    /**
     * Средняя память не влезла в отведённый размер и обрезана: часть её пунктов
     * больше не доходит до системного промпта. Слышит владелец — один раз на случай.
     */
    void tellOwnerAboutWorkingMemory(long chars) {
        long ownerId = config.ownerId();
        if (ownerId <= 0) {
            return;
        }
        Toolbox available = newToolbox.get();
        available.add(tools.open(ownerId));
        loop.get().submit(new Notification(("Your working memory file %s reached its %d-character limit and had to be "
                + "cut short: the text was %d characters, so some of your own notes no longer reach your system "
                + "prompt. Open the chat with your person (id %d) and say plainly, in one short message, that the "
                + "file is too long and needs trimming by hand. Then call #wait.").formatted(
                        config.workingMemoryFile(), WorkingMemory.MAX_LENGTH, chars, ownerId),
                    available, true).from(ownerId).fromCode());
    }

    /**
     * Файл доверия вырос дольше отведённых строк и обрезан: часть записей больше
     * не доходит до системного промпта. Слышит владелец — один раз на случай.
     */
    void tellOwnerAboutTrustLedger(long lines) {
        long ownerId = config.ownerId();
        if (ownerId <= 0) {
            return;
        }
        Toolbox available = newToolbox.get();
        available.add(tools.open(ownerId));
        loop.get().submit(new Notification(("Your trust file holds %d lines while only the last %d reach your system "
                + "prompt, so the people above them are invisible to you right now. Open the chat with your "
                + "person (id %d) and say plainly, in one short message, that the file is too long and needs "
                + "trimming by hand. Then call #wait.").formatted(
                        lines, TrustLedger.MAX_LINES, ownerId), available, true).from(ownerId).fromCode());
    }

    private static String goodnightPrompt(Goodnights.Receiver receiver) {
        return ("You are about to go to bed soon. If you feel like it, say a couple of quiet goodnight "
                + "words to %s (chat id %d): if the chat is already open below, write directly; otherwise "
                + "open it first. If you would rather stay silent tonight, call #wait.")
                .formatted(knownAs(receiver), receiver.id());
    }

    private static String morningPrompt(Goodnights.Receiver receiver) {
        return ("You just woke up on your own, the night is over. If you feel like it, send your first "
                + "good-morning words to %s (chat id %d): if the chat is already open below, write directly; "
                + "otherwise open it first. If you would rather stay quiet, call #wait.")
                .formatted(knownAs(receiver), receiver.id());
    }

    private static String knownAs(Goodnights.Receiver receiver) {
        return receiver.name() == null || receiver.name().isBlank()
                ? "someone close to you"
                : receiver.name();
    }
}
