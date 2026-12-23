package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.ToolCall;

class CurrentStepTest {

    private static ToolCall call(String name) {
        return new ToolCall("id-" + name, "function", new ToolCall.Function(name, "{}"));
    }

    @Test
    void toolSeesTheWholeStepAroundIt() {
        long[] seen = new long[1];
        Toolbox tools = new Toolbox(
                Tool.simple("send", "", arguments -> {
                    seen[0] = CurrentStep.countOf("send");
                    return "ok";
                }));

        tools.invoke(List.of(call("send"), call("send")));

        assertEquals(2, seen[0], "вызовов за шаг было два — инструмент должен это видеть");
    }

    @Test
    void nothingLeaksIntoTheNextStep() {
        Toolbox tools = new Toolbox(Tool.simple("send", "", arguments -> "ok"));
        tools.invoke(List.of(call("send"), call("send")));

        assertEquals(0, CurrentStep.countOf("send"), "шаг закончился — счёт обнуляется");
        assertEquals(List.of(), CurrentStep.calls());
    }

    @Test
    void nestedInvokeRestoresOuterStepState() {
        List<ToolCall> innerCalls = List.of(call("inner"));
        List<List<String>> observed = new ArrayList<>();
        long[] outerAfterNested = new long[1];

        Toolbox inner = new Toolbox(Tool.simple("inner", "", arguments -> {
            observed.add(CurrentStep.calls().stream().map(ToolCall::name).toList());
            return "inner-ok";
        }));
        Toolbox outer = new Toolbox(
                Tool.simple("outer", "", arguments -> {
                    inner.invoke(innerCalls);
                    observed.add(CurrentStep.calls().stream().map(ToolCall::name).toList());
                    outerAfterNested[0] = CurrentStep.countOf("outer");
                    return "outer-ok";
                }),
                Tool.simple("second", "", arguments -> "second-ok"));

        outer.invoke(List.of(call("outer"), call("second")));

        assertEquals(List.of(List.of("inner"), List.of("outer", "second")), observed,
                "вложенный вызов видит свой шаг, а внешний восстанавливает исходный");
        assertEquals(1, outerAfterNested[0], "после вложенного шага счётчик внешнего шага восстановлен");
        assertEquals(List.of(), CurrentStep.calls(), "после внешнего шага контекст пуст");
    }
}
