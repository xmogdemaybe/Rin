package ru.rainedev.raine.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;
import ru.rainedev.raine.phone.ScreenMarkup;

final class ContextHygiene {

    private ContextHygiene() {}

    /**
     * Про синтаксис здесь не пишется: модель повторяет то, что видит, и запрет,
     * показанный примером, работает как подсказка.
     */
    static final String BE_TOOL_CENTRIC = """
            Your previous answer was plain text, and plain text does nothing: it is visible only to you. \
            Instruments are called through the tool_calls field of the assistant message, never as a line \
            of text describing them. Such a line is thrown away and the turn fails.

            Repeat this step now and actually call the tool. If you truly need nothing, call #wait.""";

    /**
     * Подсказка на каждом шаге: чем можно закончить ход. Память сюда не
     * предлагается — вспоминание решает код, а не напоминание.
     */
    static final String NEXT_ACTION_PREFIX =
            "What's your next action? Use a `tool` to act. The following tools available: ";

    /** Записка после частичного сбоя: часть действий уже состоялась. */
    static final String PARTIAL_NOTE_PREFIX =
            "Earlier successful actions have already happened. Do not repeat them. ";

    private record TailInsertion(String prefix, boolean singleLine) {}

    /**
     * Хвосты, которые цикл дописывает к tool-результату. singleLine решает,
     * можно ли срезать только последнюю строку: причина PartialFailure
     * бывает многострочной.
     */
    private static final List<TailInsertion> TOOL_TAIL_INSERTIONS = List.of(
            new TailInsertion(NEXT_ACTION_PREFIX, true),
            new TailInsertion(PARTIAL_NOTE_PREFIX, false)
    );

    /**
     * Служебные строки, которые цикл добавляет в историю. Пересказ дневника
     * вырезает их по списку: новая приписка, не попавшая сюда, однажды уедет
     * в дневник как слова разговора.
     */
    static List<String> serviceInsertions() {
        return Stream.concat(
                Stream.of(BE_TOOL_CENTRIC),
                TOOL_TAIL_INSERTIONS.stream().map(TailInsertion::prefix))
                .toList();
    }

    /**
     * Копия истории без пингов, их черновиков и служебных подсказок следующего
     * шага. Исходный контекст не правится: его читают пересказ дневника,
     * трёхдневная сводка памяти и запрос эмбеддингов.
     */
    static List<Message> withoutServedPings(List<Message> history) {
        List<Message> kept = new ArrayList<>();
        for (Message message : history) {
            String text = message.content();
            if (text != null && text.startsWith(BE_TOOL_CENTRIC)) {
                if (!kept.isEmpty()) {
                    Message previous = kept.getLast();
                    if (previous.role() == Message.Role.ASSISTANT && previous.toolCallsOrEmpty().isEmpty()) {
                        kept.removeLast();
                    }
                }
                continue;
            }
            if (message.role() == Message.Role.TOOL && text != null && !text.isEmpty()) {
                message = stripToolServiceTail(message);
            }
            kept.add(message);
        }
        return kept;
    }

    private static Message stripToolServiceTail(Message message) {
        String text = message.content();
        for (TailInsertion insertion : TOOL_TAIL_INSERTIONS) {
            if (!insertion.singleLine()) {
                continue;
            }
            int lastNl = text.lastIndexOf('\n');
            int lineStart = lastNl + 1;
            if (text.startsWith(insertion.prefix(), lineStart)) {
                return message.withContent(lastNl < 0 ? "" : text.substring(0, lastNl));
            }
        }
        for (TailInsertion insertion : TOOL_TAIL_INSERTIONS) {
            if (insertion.singleLine()) {
                continue;
            }
            int at = text.lastIndexOf("\n" + insertion.prefix());
            if (at < 0 && text.startsWith(insertion.prefix())) {
                at = 0;
            }
            if (at >= 0) {
                return message.withContent(text.substring(0, at));
            }
        }
        return message;
    }

    static void appendToLast(List<Message> context, String addition) {
        Message last = context.getLast();
        String base = Objects.requireNonNullElse(last.content(), "");
        String updated = base.isEmpty() ? addition : base + "\n" + addition;
        context.set(context.size() - 1, last.withContent(updated));
    }

    static void appendContext(List<Message> context, Message message) {
        String shelf = ScreenMarkup.extractShelf(message.content());
        if (shelf != null && shelf.equals(lastShelf(context))) {
            message = message.withContent(ScreenMarkup.stripShelf(message.content()));
        }
        context.add(message);
    }

    static String lastShelf(List<Message> context) {
        for (int i = context.size() - 1; i >= 0; i--) {
            String shelf = ScreenMarkup.extractShelf(context.get(i).content());
            if (shelf != null) {
                return shelf;
            }
        }
        return null;
    }

    static void removeSpentOpen(Notification notification, List<ToolCall> calls, List<Message> results) {
        if (!notification.tools().names().contains("open")) {
            return;
        }
        for (int i = 0; i < calls.size(); i++) {
            ToolCall call = calls.get(i);
            String arguments = call.arguments();
            boolean zeroArgs = arguments == null || arguments.isBlank()
                    || arguments.replaceAll("\\s", "").equals("{}");
            if (!"open".equals(call.name()) || !zeroArgs) {
                continue;
            }
            String result = results.get(i).content();
            if (result == null || result.isBlank() || Toolbox.NOTHING_WORKED.equals(result)
                    || result.startsWith("Инструмент 'open' сейчас недоступен")) {
                continue;
            }
            notification.tools().remove("open");
            return;
        }
    }

    /**
     * Куда подмешивать память: перед последним сообщением человека.
     * <p>
     * Ответ инструмента и реплика модели — не её место: вклеенная внутрь
     * {@code role=tool}, страница дневника прятала настоящий ответ тулзы в
     * конце пятикилобайтового сообщения, и следующий шаг модель решала так,
     * будто действие уже выполнено.
     *
     * @return индекс сообщения или -1, если подмешивать не во что
     */
    static int recallTarget(List<Message> context) {
        if (context.isEmpty()) {
            return -1;
        }
        Message last = context.getLast();
        return last.role() == Message.Role.USER ? context.size() - 1 : -1;
    }
}
