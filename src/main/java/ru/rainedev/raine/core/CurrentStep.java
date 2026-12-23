package ru.rainedev.raine.core;

import java.util.List;
import ru.rainedev.raine.llm.ToolCall;

/**
 * Что модель решила сделать на этом шаге — целиком, а не по одному вызову.
 * <p>
 * Инструменту иногда важно знать, один ли он в ходе. Отправка одной длинной
 * реплики и отправка трёх коротких подряд выглядят одинаково изнутри
 * отдельного вызова, а придираться стоит только к первой. Открыть же два
 * разных чата за один шаг нельзя вовсе: это верный признак путаницы.
 * <p>
 * Ход обрабатывается на одном потоке от начала до конца, поэтому список
 * живёт рядом с ним и не смешивается с чужими.
 */
public final class CurrentStep {

    private static final ThreadLocal<List<ToolCall>> CALLS = new ThreadLocal<>();

    private CurrentStep() {}

    static List<ToolCall> push(List<ToolCall> calls) {
        List<ToolCall> previous = CALLS.get();
        CALLS.set(calls == null ? List.of() : List.copyOf(calls));
        return previous;
    }

    static void pop(List<ToolCall> previous) {
        if (previous == null) {
            CALLS.remove();
        } else {
            CALLS.set(previous);
        }
    }

    /** Сколько раз этот инструмент вызван на текущем шаге. */
    public static long countOf(String toolName) {
        return calls().stream().filter(call -> toolName.equals(call.name())).count();
    }

    public static List<ToolCall> calls() {
        List<ToolCall> current = CALLS.get();
        return current == null ? List.of() : current;
    }
}
