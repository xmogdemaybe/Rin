package ru.rainedev.raine.tools;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.LowQualityException;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.image.ImageGenerator;
import ru.rainedev.raine.speech.VoiceGenerator;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;
import ru.rainedev.raine.vision.TelegramMedia;

final class MediaCaptureTools {

    private static final Logger log = LoggerFactory.getLogger(MediaCaptureTools.class);

    /** Длинное голосовое никто не слушает. */
    private static final int MAX_VOICE_LENGTH = 400;

    /** Слова, выдающие ремарку вместо самой речи. */
    private static final List<String> NARRATION_WORDS =
            List.of("голосом", "тоном", "говорит ", "voice", "tone", "says ");

    /** Сообщает, чем закончилась фоновая съёмка. */
    @FunctionalInterface
    interface PhotoOutcome {
        void report(long chatId, boolean ready, String message);
    }

    private final Telegram telegram;
    private final TelegramActions actions;
    private final Supplier<TelegramMedia> media;
    private Path gallery = Path.of("data/gallery");
    private Path voiceDir = Path.of("data/voice_messages");
    private Supplier<String> speechPrompt =
            () -> "Exactly what you want to say in the voice message";
    private VoiceGenerator voice;
    private ImageGenerator camera;
    private PhotoOutcome photoOutcome = (chatId, ready, message) -> { };

    MediaCaptureTools(Telegram telegram, TelegramActions actions, Supplier<TelegramMedia> media) {
        this.telegram = telegram;
        this.actions = actions;
        this.media = media;
    }

    Path galleryPath() {
        return gallery;
    }

    Path voiceDirPath() {
        return voiceDir;
    }

    boolean hasCamera() {
        return camera != null && camera.isAvailable();
    }

    boolean hasVoice() {
        return voice != null && voice.isAvailable();
    }

    /**
     * Папка снимков. Настраивается сама, независимо от генератора: готовые
     * фото в ней остаются, даже когда рисовать нечем, — и их можно выкладывать.
     */
    void gallery(Path gallery) {
        this.gallery = gallery;
    }

    /** Съёмка подключается отдельно: без ключа генерации инструмента просто не будет. */
    void camera(ImageGenerator camera, PhotoOutcome outcome) {
        this.camera = camera;
        this.photoOutcome = outcome;
    }

    /**
     * Снимок. Готовый файл кладётся в галерею, а отправляется отдельно —
     * так она может посмотреть на результат и переснять, если не понравился.
     */
    Tool takePhoto(long chatId) {
        return Tool.named("take_photo")
                .describedAs("Takes a photo — a selfie, surroundings, anything. Returns a filename you can then "
                        + "send with send_telegram_message. Describe the vibe, not a complex composition.")
                .requiredString("photo_desc", "What the photo should show. Describe yourself in the third "
                        + "person (\"she\"), not as \"I\" — the camera reads a description, not a diary. "
                        + "Avoid complex composition — set the vibe instead. Example: \"She makes a playful "
                        + "selfie\". The camera only knows what you look like: to put someone else in the frame, "
                        + "name them and describe their appearance as specifically as you can. Example: "
                        + "\"Selfie with her sister: anime young female, gold eyes, white hair, "
                        + "white dress, black socks\".")
                // съёмка — действие: чат сразу показывает «загружает фото…»,
                // а сам снимок в безопасном режиме некуда отправить
                .mutating()
                .build(arguments -> {
                    String wish = arguments.path("photo_desc").asText("").strip();
                    if (wish.isEmpty()) {
                        throw new LowQualityException("Опиши, что должно быть на снимке.");
                    }
                    if (camera.isBusy()) {
                        return "You are already taking a photo. Wait until it is ready — you will be told. "
                                + "Do not start another one.";
                    }

                    boolean started = camera.takeInBackground(wish,
                            photo -> photoOutcome.report(chatId, true, photo.getFileName().toString()),
                            reason -> photoOutcome.report(chatId, false, reason));
                    if (!started) {
                        return "You are already taking a photo. Wait until it is ready.";
                    }

                    actions.uploadingPhoto(chatId);
                    log.info("Съёмка начата: {}", wish);
                    // управление возвращается сразу: очередь бывает занята десятками
                    // минут, и ждать её, замерев посреди разговора, нельзя
                    return "You started taking a photo. It takes a while — carry on talking, "
                            + "you will be notified when it is ready. Do not call take_photo again meanwhile.";
                });
    }

    /** Голос подключается отдельно: без ключа синтеза инструмента просто не будет. */
    void voice(VoiceGenerator voice, Path voiceDir, Supplier<String> speechPrompt) {
        this.voice = voice;
        this.voiceDir = voiceDir;
        this.speechPrompt = speechPrompt;
    }

    /**
     * Голосовое сообщение. В описании инструмента важно подчеркнуть, что текст —
     * это ровно то, что будет произнесено: иначе модель пишет «Raine говорит
     * игриво...», и это зачитывается вслух.
     */
    Tool recordAudio(long chatId) {
        return Tool.named("record_audio")
                .describedAs("Records a voice message and stores it. The text you provide is exactly what will be "
                        + "said out loud — no narration, no third person, no stage directions. Returns a filename; "
                        + "send it with send_telegram_message using audio_filename.")
                // описание параметра берётся из промпта: это часть характера,
                // а не техническая подпись — правится без пересборки
                .requiredString("audio_desc", speechPrompt.get())
                .mutating()
                .build(arguments -> {
                    String text = arguments.path("audio_desc").asText("").strip();
                    if (text.isEmpty()) {
                        throw new LowQualityException("Нечего произносить — напиши, что сказать голосом.");
                    }
                    if (text.length() > MAX_VOICE_LENGTH) {
                        throw new LowQualityException(
                                "Слишком длинно для голосового (%d символов). Скажи короче.".formatted(text.length()));
                    }
                    // ремарка вроде «говорит игривым тоном» будет зачитана вслух
                    // ровно так, как написана
                    String lower = text.toLowerCase();
                    for (String narration : NARRATION_WORDS) {
                        if (lower.contains(narration)) {
                            throw new LowQualityException(
                                    "Не описывай, как ты это говоришь — напиши только сами слова. Вместо "
                                    + "«говорит игриво: привет» просто «привет».");
                        }
                    }
                    actions.recordingVoice(chatId);
                    var recorded = voice.speak(text);
                    // не отправляем сразу: запись сохраняется, а отправку она делает
                    // отдельным шагом — так же, как со снимком
                    log.info("Голосовое записано: {}", recorded.file().getFileName());
                    return "Voice message recorded.\n\nFilename: %s\n\nSend it with send_telegram_message "
                            .formatted(recorded.file().getFileName()) + "using audio_filename.";
                });
    }

    /** Аватарка — по ней понятно, как выглядит собеседник. */
    Tool chatPhoto(long chatId) {
        return Tool.simple("get_chat_photo", "Looks at the profile photo of this chat.", arguments -> {
            TelegramMedia current = media.get();
            if (current == null || !current.sees()) {
                return "You can't see photos right now.";
            }
            return telegram.chatPhoto(chatId)
                    .map(photo -> current.describeAvatar(photo))
                    .filter(described -> !described.isBlank())
                    // без этой оговорки она заговорит о фотографии так, будто её
                    // только что прислали, а это аватарка
                    .map(described -> described + "\nThis is their profile photo. If you mention it, make clear "
                            + "you are talking about their avatar.")
                    .orElse("This chat has no profile photo.");
        });
    }
}
