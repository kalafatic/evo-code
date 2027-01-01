package eu.kalafatic.evocode.config.provider;

import eu.kalafatic.evocode.core.model.MessageRole;

import java.util.ArrayList;
import java.util.List;

/**
 * Provider-level chat message normalization.
 *
 * <p>Some OpenAI-compatible runtimes (notably llama.cpp with the Qwen3.8 Jinja chat
 * template) reject any request containing more than one system message or any system
 * message that is not the first message. EVO-Code legitimately builds several system
 * sections (system prompt, platform context, agent/conversation profiles, structured
 * input, running history summary), so adapters normalize the message list before wire
 * serialization: every system message is merged into one leading system message in
 * its original content order; all non-system messages keep their exact order, roles,
 * tool calls and tool call ids. No content is dropped or reworded.</p>
 *
 * <p>Adapters that natively accept multiple system messages (for example Ollama)
 * receive the same normalized content, which keeps the provider contract uniform and
 * preserves all system instructions and their relative order.</p>
 */
public final class SystemMessageNormalizer {

    private SystemMessageNormalizer() {
    }

    /**
     * Returns a message list with at most one system message, always positioned first,
     * containing the concatenated content of every original system message in order
     * (separated by a blank line). Non-system messages are unchanged and keep their
     * relative order.
     */
    public static List<ChatMessage> normalize(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        StringBuilder system = new StringBuilder();
        List<ChatMessage> rest = new ArrayList<>();
        boolean hasSystem = false;
        for (ChatMessage message : messages) {
            if (message == null) {
                continue;
            }
            if (message.role() == MessageRole.SYSTEM) {
                String content = message.content() == null ? "" : message.content();
                if (hasSystem && system.length() > 0 && !content.isEmpty()) {
                    system.append("\n\n");
                }
                system.append(content);
                hasSystem = true;
            } else {
                rest.add(message);
            }
        }
        if (!hasSystem) {
            return List.copyOf(rest);
        }
        List<ChatMessage> normalized = new ArrayList<>(rest.size() + 1);
        normalized.add(ChatMessage.system(system.toString()));
        normalized.addAll(rest);
        return List.copyOf(normalized);
    }
}
