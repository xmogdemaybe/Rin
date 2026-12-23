package ru.rainedev.raine.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Map;

/** Инструмент, доступный модели. Действовать она может только через них. */
public record Tool(String name, String description, ObjectNode parameters, OutcomeHandler handler,
                   boolean mutates) {

    /**
     * Фактический итог вызова инструмента: что видит модель, состоялось ли видимое
     * действие и была ли доставлена реплика человеку.
     */
    public record Outcome(String output, boolean acted, boolean replyDelivered) {

        public Outcome {
            output = output == null ? "" : output;
            acted = acted || replyDelivered;
        }

        public static Outcome text(String output) {
            return new Outcome(output, false, false);
        }

        public static Outcome acted(String output) {
            return new Outcome(output, true, false);
        }

        public static Outcome delivered(String output) {
            return new Outcome(output, true, true);
        }
    }

    @FunctionalInterface
    public interface OutcomeHandler {
        Outcome call(JsonNode arguments, java.util.function.Consumer<Tool> addTool);
    }

    @FunctionalInterface
    public interface SimpleOutcomeHandler {
        Outcome call(JsonNode arguments);
    }

    /**
     * Обработчик, которому нужен набор инструментов текущего хода. Открытие чата
     * добавляет в него отправку — и она обязана исчезнуть вместе с этим ходом,
     * иначе сообщение уйдёт в чат, открытый когда-то раньше.
     */
    @FunctionalInterface
    public interface ContextualHandler {
        String call(JsonNode arguments, java.util.function.Consumer<Tool> addTool);
    }

    @FunctionalInterface
    public interface Handler {
        /**
         * @return текст результата — его увидит модель
         * @throws LowQualityException если результат вышел плохим и стоит попробовать иначе
         */
        String call(JsonNode arguments);
    }

    /** Описание в формате, который понимает OpenAI-совместимый эндпоинт. */
    public ObjectNode asJson() {
        ObjectNode function = JsonNodeFactory.instance.objectNode();
        function.put("name", name);
        function.put("description", description);
        function.set("parameters", parameters);

        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("type", "function");
        root.set("function", function);
        return root;
    }

    public static Builder named(String name) {
        return new Builder(name);
    }

    /** Инструмент без параметров — например, «подождать». */
    public static Tool simple(String name, String description, Handler handler) {
        return named(name).describedAs(description).build(handler);
    }

    public Outcome callOutcome(JsonNode arguments, java.util.function.Consumer<Tool> addTool) {
        Outcome outcome = handler.call(arguments, addTool);
        return outcome == null ? Outcome.text("") : outcome;
    }

    public Outcome callOutcome(JsonNode arguments) {
        return callOutcome(arguments, added -> { });
    }

    public String call(JsonNode arguments, java.util.function.Consumer<Tool> addTool) {
        return callOutcome(arguments, addTool).output();
    }

    /** Вызов без набора инструментов — для тестов и простых случаев. */
    public String call(JsonNode arguments) {
        return callOutcome(arguments).output();
    }

    public static final class Builder {

        private final String name;
        private String description = "";
        private final Map<String, ObjectNode> properties = new LinkedHashMap<>();
        private final java.util.List<String> required = new java.util.ArrayList<>();
        private boolean mutates;

        private Builder(String name) {
            this.name = name;
        }

        /**
         * Помечает инструмент как действие: оно меняет Telegram — сообщение,
         * реакция, удаление. В режиме только чтения такой инструмент до модели
         * не доходит, и просить о пощаде словами промпта не приходится.
         */
        public Builder mutating() {
            this.mutates = true;
            return this;
        }

        public Builder describedAs(String description) {
            this.description = description;
            return this;
        }

        public Builder requiredString(String property, String description) {
            return property(property, "string", description, true);
        }

        public Builder optionalString(String property, String description) {
            return property(property, "string", description, false);
        }

        public Builder requiredInteger(String property, String description) {
            return property(property, "integer", description, true);
        }

        /** Числа с плавающей точкой: оценки вроде «насколько сильно». */
        public Builder optionalNumber(String property, String description) {
            return property(property, "number", description, false);
        }

        /** С булевыми параметрами модели справляются надёжнее, чем со строкой «true». */
        public Builder optionalBoolean(String property, String description) {
            return property(property, "boolean", description, false);
        }

        private Builder property(String property, String type, String description, boolean isRequired) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            node.put("type", type);
            node.put("description", description);
            properties.put(property, node);
            if (isRequired) {
                required.add(property);
            }
            return this;
        }

        public Tool build(Handler handler) {
            return buildContextual((arguments, addTool) -> handler.call(arguments));
        }

        /** Для инструментов, которые открывают доступ к другим инструментам. */
        public Tool buildContextual(ContextualHandler handler) {
            boolean isMutating = this.mutates;
            return buildOutcome((arguments, addTool) -> {
                String result = handler.call(arguments, addTool);
                return isMutating ? Outcome.acted(result) : Outcome.text(result);
            });
        }

        public Tool buildOutcome(SimpleOutcomeHandler handler) {
            return buildOutcome((arguments, addTool) -> handler.call(arguments));
        }

        public Tool buildOutcome(OutcomeHandler handler) {
            ObjectNode parameters = JsonNodeFactory.instance.objectNode();
            parameters.put("type", "object");
            ObjectNode props = parameters.putObject("properties");
            properties.forEach(props::set);
            parameters.putArray("required").addAll(required.stream().map(JsonNodeFactory.instance::textNode).toList());
            parameters.put("additionalProperties", false);
            return new Tool(name, description, parameters, handler, mutates);
        }
    }
}
