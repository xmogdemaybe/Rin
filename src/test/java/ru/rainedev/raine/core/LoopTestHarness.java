package ru.rainedev.raine.core;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;
import ru.rainedev.raine.memory.Audience;
import ru.rainedev.raine.memory.DiaryMarkup;
import ru.rainedev.raine.memory.Memory;

/** Общие заглушки и вспомогательные функции для тестов {@link NotificationLoop}. */
final class LoopTestHarness {

    private LoopTestHarness() {
    }

    /** Заглушка вместо модели: отдаёт заранее заготовленные ответы по очереди. */
    static final class ScriptedLlm implements LlmClient {
        private final Deque<ChatResponse> scripted = new ArrayDeque<>();
        final List<List<Message>> seenContexts = new ArrayList<>();
        final List<JsonNode> seenTools = new ArrayList<>();
        final List<String> seenPrompts = new ArrayList<>();
        final List<String> toolChoices = new ArrayList<>();
        int calls;

        private ChatResponse repeating;

        void willRespond(ChatResponse response) {
            scripted.addLast(response);
        }

        /** Отвечать так всегда — для проверки зациклившейся модели. */
        void alwaysRespond(ChatResponse response) {
            repeating = response;
        }

        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools, String toolChoice) {
            toolChoices.add(toolChoice);
            return chat(systemPrompt, history, tools);
        }

        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            calls++;
            seenContexts.add(List.copyOf(history));
            seenTools.add(tools);
            seenPrompts.add(systemPrompt);
            if (!scripted.isEmpty()) {
                return scripted.removeFirst();
            }
            return repeating != null ? repeating : finishing();
        }

        @Override
        public double[] embedding(String input) {
            return new double[] {0};
        }
    }

    static ChatResponse withToolCalls(List<ToolCall> calls, long tokens) {
        Message message = new Message(Message.Role.ASSISTANT, "", calls, null, null);
        return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")),
                new ChatResponse.Usage(tokens, 0, tokens));
    }

    static ChatResponse plainText(String text) {
        Message message = new Message(Message.Role.ASSISTANT, text, List.of(), null, null);
        return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, message, "stop")),
                ChatResponse.Usage.EMPTY);
    }

    static ChatResponse finishing() {
        return withToolCalls(List.of(call("wait")), 10);
    }

    /** Отказ контент-фильтра: ответ пришёл, но в нём ни текста, ни вызовов. */
    static ChatResponse refused() {
        Message message = new Message(Message.Role.ASSISTANT, "", List.of(), null, null);
        return new ChatResponse("id", "test",
                List.of(new ChatResponse.Choice(0, message, "content_filter: PROHIBITED_CONTENT")),
                new ChatResponse.Usage(42_069, 0, 42_069));
    }

    static ToolCall call(String name) {
        return new ToolCall("call_" + name, "function", new ToolCall.Function(name, "{}"));
    }

    static NotificationLoop loopWith(ScriptedLlm llm, Toolbox tools) {
        return new NotificationLoop(llm, () -> "системный промпт", tools, 40_000);
    }

    /** Снимок чата с полкой и пояснением — как его собирают TelegramTools и ChatScreen. */
    static Toolbox screenWithShelf(String marker) {
        return new Toolbox(Tool.simple("open", "Открывает чат", arguments -> """
                You switched to the chat "papik" in Telegram. You see last messages:
                <message message_id="1">привет, %s</message>

                <instructions>
                You are in private chat with papik. Answer as yourself.
                </instructions>

                <favourite_stickers>
                Your own stickers. Send one with #sticker_send(sticker_id) — no need to look them up.
                  - sticker_id="1" emoji="❤️": Chibi anime character with white hair and cat ears.
                </favourite_stickers>
                """.formatted(marker)));
    }

    static String screen(String sticker) {
        return """
                You switched to a chat in Telegram.
                <message message_id="1">привет</message>
                <favourite_stickers>
                  - sticker_id="%s" emoji="❤️": Chibi anime character.
                </favourite_stickers>
                """.formatted(sticker);
    }

    /** Сколько сообщений в истории содержат метку. */
    static int withText(List<Message> history, String needle) {
        int hits = 0;
        for (Message message : history) {
            String text = message.content();
            if (text != null && text.contains(needle)) {
                hits++;
            }
        }
        return hits;
    }

    /** Её реплика без вызовов — черновик промавшего шага. */
    static Message draftOf(String intention) {
        return new Message(Message.Role.ASSISTANT, "- intention: " + intention, List.of(), null, null);
    }

    /** Шаг, который модель исполнила: у него есть tool_calls. */
    static Message servedStep() {
        return new Message(Message.Role.ASSISTANT, "",
                List.of(new ToolCall("c1", "function", new ToolCall.Function("wait", "{}"))), null, null);
    }

    static Message pingOf() {
        return Message.user(NotificationLoop.serviceInsertions().getFirst());
    }

    /** Память, которая на каждый ход поднимает свою страницу. */
    static final class RotatingMemory implements Memory {
        final Set<Long> injected = new java.util.HashSet<>();
        int restores;
        private int turn;

        @Override
        public String recall(List<Message> recentContext, Audience audience) {
            turn++;
            injected.add((long) turn);
            return DiaryMarkup.page("[from: your private chat with your person]", "страница номер " + turn);
        }

        @Override
        public Set<Long> markInjected() {
            return Set.copyOf(injected);
        }

        @Override
        public void restoreInjected(Set<Long> snapshot) {
            restores++;
            injected.clear();
            injected.addAll(snapshot);
        }
    }

    /** Память с отпечатками: как настоящая, но без дневника и эмбеддингов. */
    static final class RecallingMemory implements Memory {
        final Set<Long> injected = new java.util.HashSet<>();

        @Override
        public String recall(List<Message> recentContext, Audience audience) {
            injected.add(42L);
            return DiaryMarkup.page("[from: your private chat with your person]",
                    "мы ездили на Байкал");
        }

        @Override
        public Set<Long> markInjected() {
            return Set.copyOf(injected);
        }

        @Override
        public void restoreInjected(Set<Long> snapshot) {
            injected.clear();
            injected.addAll(snapshot);
        }
    }

    /** Действие, видимое человеку: отправка, реакция, стикер. */
    static Tool mutating(String name, List<String> acted) {
        return Tool.named(name).describedAs(name).mutating().build(arguments -> {
            acted.add(name);
            return "ok";
        });
    }

    /** Чат открывается сам и приносит инструменты переписки. */
    static Tool opening(Tool... appears) {
        return Tool.named("open").describedAs("opens the chat").buildContextual((arguments, addTool) -> {
            for (Tool tool : appears) {
                addTool.accept(tool);
            }
            return "CHAT OPENED";
        });
    }

    static String seenText(ScriptedLlm llm) {
        return String.join("\n", llm.seenContexts.getLast().stream()
                .map(Message::content)
                .filter(text -> text != null)
                .toList());
    }

    /** Куда память уходит зрителю — ловим сам зритель, а не его строку. */
    static List<Audience> audienceSpy(NotificationLoop loop) {
        List<Audience> seen = new ArrayList<>();
        loop.memory((ctx, audience) -> {
            seen.add(audience);
            return "";
        });
        return seen;
    }
}
