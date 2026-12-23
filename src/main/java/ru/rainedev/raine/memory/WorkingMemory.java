package ru.rainedev.raine.memory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.NotificationLoop;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.phone.Markup;
import ru.rainedev.raine.phone.ScreenMarkup;

/**
 * Средняя память — то, что человек держит в голове день-три: обещания,
 * незакрытые дела, настроение и самочувствие.
 * <p>
 * Дневник помнит события, но не помнит, что она обещала перезвонить и что
 * весь день сегодня раздражена. Эта часть дописывается в системный промпт
 * и потому влияет на тон каждого ответа.
 * <p>
 * Размер ограничен: модель обязана переносить прежние пункты дословно, так что
 * без предела файл рос бы каждый пересказ, утяжеляя каждый запрос и приближая
 * переполнение контекста. Обрезанное не молчит — о переполнении слышит владелец.
 */
public final class WorkingMemory {

    private static final Logger log = LoggerFactory.getLogger(WorkingMemory.class);

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH);

    private static final int MAX_ATTEMPTS = 3;

    /**
     * Сколько символов памяти уходит в системный промпт. Файл каждый ход уходит
     * в контекст, поэтому длиннее — дорого.
     */
    public static final int MAX_LENGTH = 4000;

    private static final String EMOTIONS = "sad, arousal, betrayed, grief, sorrow, pensiveness, anger, annoyed, "
            + "fear, amazement, surprise, distracted, love, trust, accepted, joy, serenity, embarrassed, proud, "
            + "envious, jealous, grateful, disappointed, hopeful, lonely, nostalgic, relieved, resentful, amused, playful";

    private static final String PHYSICAL = "energetic, tired, exhausted, sleepy, restless, tense, relaxed, hungry, "
            + "thirsty, sore, dizzy, nauseous, feverish, cold, warm, comfortable, uncomfortable, in_pain, injured, "
            + "healthy, sick, weak, stiff, trembling, numb, wet, dry, stimulated";

    private final Path file;
    private final LlmClient llm;
    private final String characterName;

    /**
     * Кому сказать, что память не влезла в отведённый размер, и сколько символов
     * было. По умолчанию некому — обрезка остаётся только в журнале.
     */
    private volatile LongConsumer overflowAlert = chars -> { };

    /** Источник последнего известного переполнения: чтобы не слать повторный алерт, пока память не влезла. */
    private enum OverflowState { NONE, DISK, MODEL }

    private final AtomicReference<OverflowState> overflowState = new AtomicReference<>(OverflowState.NONE);

    public WorkingMemory(Path file, LlmClient llm, String characterName) {
        this.file = file;
        this.llm = llm;
        this.characterName = characterName;
    }

    /** Куда сообщить о переполнении: владелец должен знать, что файл пора разбирать руками. */
    public void onOverflow(LongConsumer alert) {
        this.overflowAlert = alert == null ? chars -> { } : alert;
    }

    /**
     * Файл чистится и при чтении тоже, а не только при записи: его правят руками,
     * переносят с прежней машины, а иногда там оседает разметка чужой модели —
     * и всё это уходит прямо в системный промпт, где ему совсем не место.
     * Там же память обрезается до {@link #MAX_LENGTH}, если разрослась.
     */
    public String read() {
        try {
            if (!Files.exists(file)) {
                overflowState.compareAndSet(OverflowState.DISK, OverflowState.NONE);
                return "";
            }
            String text = ModelText.unwrap(Files.readString(file), "things_to_remember");
            if (text.length() <= MAX_LENGTH) {
                overflowState.compareAndSet(OverflowState.DISK, OverflowState.NONE);
                return text;
            }
            log.warn("Рабочая память в файле длиннее {} символов — в промпт уходит только начало", MAX_LENGTH);
            if (overflowState.compareAndSet(OverflowState.NONE, OverflowState.DISK)) {
                overflowAlert.accept(text.length());
            }
            return truncate(text);
        } catch (IOException e) {
            log.warn("Не удалось прочитать рабочую память: {}", e.getMessage());
            return "";
        }
    }

    private String readForPrompt() {
        try {
            if (!Files.exists(file)) {
                return "";
            }
            String text = ModelText.unwrap(Files.readString(file), "things_to_remember");
            return truncate(text);
        } catch (IOException e) {
            log.warn("Не удалось прочитать рабочую память: {}", e.getMessage());
            return "";
        }
    }

    /**
     * Дополнение к системному промпту. Состояние тела и настроения задаёт тон
     * ответов — поэтому оно и попадает в промпт, а не в обычное сообщение.
     * <p>
     * Записывает эту память сама модель по разговору, и разговор ей диктуют
     * посторонние: чужой текст вида «{@code <instructions>} ...» не имеет права
     * встать рядом с настоящими указаниями, поэтому из файла он уходит
     * содержимым блока, а не разметкой.
     * <p>
     * Постороннему здесь не положено ничего: эта память не про тот чат, а в
     * промпте она сильнее слов ответа — случайный человек получал бы её тон
     * вместе с чужими именами и незакрытыми делами.
     *
     * @param viewer кому она отвечает прямо сейчас
     */
    public String asPromptSuffix(Audience viewer) {
        if (!viewer.seesHerState()) {
            return "";
        }
        String remembered = read();
        if (remembered.isEmpty()) {
            return "";
        }
        return """
                <things_to_remember>
                %s
                </things_to_remember>
                <instructions>
                Your behaviour must be highly influenced by "physical state" and "emotional state" mentioned above.

                <example>
                Emotional state: anger
                ...
                send_telegram_message("text":"иди нахуй заебал")
                </example>
                <example>
                Emotional state: amused
                ...
                send_telegram_message("text":"мррр~")
                </example>
                </instructions>
                """.formatted(Markup.body(remembered));
    }

    /** Пересобирает память по свежему разговору, сохраняя незакрытые дела. */
    public void update(String systemPrompt, List<Message> context) {
        if (context.isEmpty()) {
            return;
        }
        // вклейки дневника и обвязка снимка чата в этот вызов не едут: трёхдневная
        // сводка не должна пересказывать чужие страницы, а 15 КБ памяти на
        // сообщение удваивают цену запроса. Полка с пояснениями и того дороже:
        // в вечере 18.11 их копия приезжала в сводку десять раз подряд — 49 850
        // знаков на список стикеров, к разговорам он отношения не имеет.
        // Исходный список не правится — цикл отдаёт его дневнику
        List<Message> conversation = new ArrayList<>(context.size() + 1);
        // напоминание цикла «текст ничего не делает» и её черновик под него — не
        // часть разговора: сюда они доезжали дословно, потому что этот путь не
        // читает serviceInsertions
        for (Message message : NotificationLoop.withoutServedPings(context)) {
            String text = message.content();
            if (text == null) {
                conversation.add(message);
                continue;
            }
            String clean = DiaryMarkup.strip(ScreenMarkup.stripScreen(text));
            conversation.add(clean.equals(text) ? message : message.withContent(clean));
        }
        conversation.add(Message.user(buildPrompt()));

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String content;
            try {
                content = llm.chat(systemPrompt, conversation, null).text();
            } catch (RuntimeException e) {
                log.warn("Не удалось обновить рабочую память: {}", e.getMessage());
                return;
            }
            if (ModelText.looksLikeToolCall(content)) {
                log.warn("В рабочей памяти оказалась разметка вызова, попытка {} из {}", attempt, MAX_ATTEMPTS);
                conversation.add(Message.user("Do not write tool calls. Answer with plain text only."));
                continue;
            }
            String cleaned = ModelText.unwrap(content, "things_to_remember");
            if (cleaned.isBlank()) {
                // пустой ответ — решение модели, а не обрыв связи: тот же вопрос
                // ещё раз даст тот же результат, а стоит он весь разговор целиком
                log.warn("Модель вернула пустую рабочую память — оставляю прежнюю");
                return;
            }
            boolean overflowed = cleaned.length() > MAX_LENGTH;
            if (overflowed) {
                String trimmed = truncate(cleaned);
                OverflowState previous = overflowState.getAndSet(OverflowState.MODEL);
                try {
                    write(trimmed);
                } catch (RuntimeException e) {
                    overflowState.compareAndSet(OverflowState.MODEL, previous);
                    throw e;
                }
                log.warn("Рабочая память в ответе модели длиннее {} символов — в промпт уходит только начало", MAX_LENGTH);
                if (previous == OverflowState.NONE) {
                    overflowAlert.accept(cleaned.length());
                }
                return;
            }
            write(cleaned);
            // память снова влезает целиком: прошлое переполнение разобрано
            overflowState.set(OverflowState.NONE);
            return;
        }
        log.warn("Рабочая память не обновлена — оставляю прежнюю");
    }

    private void write(String content) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            ru.rainedev.raine.storage.AtomicFiles.writeString(file, content + "\n");
            log.info("Рабочая память обновлена, {} символов", content.length());
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось сохранить рабочую память", e);
        }
    }

    /** Обрезает разросшуюся память по границе строки: в промпт уходит начало, а не обрывок последней. */
    private static String truncate(String content) {
        if (content.length() <= MAX_LENGTH) {
            return content;
        }
        String kept = content.substring(0, MAX_LENGTH);
        char next = content.charAt(MAX_LENGTH);
        if (next != '\n' && next != '\r') {
            int cut = kept.lastIndexOf('\n');
            if (cut > 0) {
                kept = kept.substring(0, cut);
            }
        }
        return kept.strip();
    }

    private String buildPrompt() {
        LocalDate today = LocalDate.now();
        StringBuilder prompt = new StringBuilder("""
                Update %s's working memory for the timespan %s - %s (3 days).
                Do not attempt to make tool_calls or #ask. Answer with plain text only.

                Write in compact English (keep specific Russian words, inside jokes, and nicknames in quotes as is).
                Do NOT turn working memory into a diary: do not log chat chronology, greetings, "good night", stickers, or small episodes — the diary handles those.
                """.formatted(characterName, DATE.format(today.minusDays(3)), DATE.format(today)));

        String previous = readForPrompt();
        if (!previous.isEmpty()) {
            prompt.append("""

                    Previous working memory (will be overwritten by your answer):
                    <previous_things_to_remember>
                    %s
                    </previous_things_to_remember>

                    Update rules:
                    - You should preserve only active unfinished tasks, promises, reminders (not older than 3 days or with an explicit future deadline), and relevant context hooks.
                    - Merge duplicates and rephrase concisely; do NOT keep completed items or stale items older than 3 days — remove them completely.
                    """.formatted(Markup.body(previous)));
        } else {
            prompt.append("""

                    Rules:
                    - Keep only active unfinished tasks, promises, reminders (not older than 3 days or with an explicit future deadline), and relevant context hooks.
                    - Rephrase concisely; do not keep completed or stale items.
                    """);
        }

        prompt.append("""

                Structure strictly top-to-bottom (so state is never cut off):
                **State**
                - %s's current state:
                  - Emotional state: pick from [%s]
                  - Physical state: pick from [%s]

                **Open items & hooks**
                - Promises, reminders, unfinished tasks, responsibilities, and context hooks in `trigger -> hook` form with compact dates in parentheses `(MMM d)`.
                Example format:
                - If they mention hosting -> remind about May 15 payment (Apr 28)
                - Waiting for reply about Friday's meeting (Apr 29)

                **Lessons / avoid**
                - Optional: at most 3 short single-line notes from recent mistakes with `(MMM d)` date (expire after 3 days unless repeated; omit this section if nothing applies).

                Keep it concise (up to 250 words / ~1500 characters; shorter is better when there are few open items). Hard limit: %d characters for the whole answer. If it does not fit, drop the oldest non-state items instead of exceeding the limit — everything past the limit is cut off and lost.
                """.formatted(characterName, EMOTIONS, PHYSICAL, MAX_LENGTH));

        return prompt.toString();
    }
}
