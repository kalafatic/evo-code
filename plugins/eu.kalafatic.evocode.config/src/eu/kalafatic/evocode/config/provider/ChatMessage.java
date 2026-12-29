package eu.kalafatic.evocode.config.provider;

import eu.kalafatic.evocode.core.model.MessageRole;

import java.util.List;
import java.util.Objects;

/**
 * One chat message in a completion request. The optional {@code images} list carries
 * base64 data URLs for providers with image-input support; text-only providers ignore it.
 *
 * <p>An assistant message may carry normalized {@link ToolCallSpec}s ({@code toolCalls})
 * so native function calling round-trips through the conversation. A message with role
 * {@link MessageRole#TOOL} carries the originating call's id in {@code toolCallId} so
 * the adapter can bind a tool result back to its call.</p>
 */
public record ChatMessage(
        MessageRole role,
        String content,
        List<String> images,
        List<ToolCallSpec> toolCalls,
        String toolCallId
) {
    public ChatMessage {
        Objects.requireNonNull(role, "role");
        content = content == null ? "" : content;
        images = images == null ? List.of() : List.copyOf(images);
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    public ChatMessage(MessageRole role, String content) {
        this(role, content, List.of(), List.of(), null);
    }

    public ChatMessage(MessageRole role, String content, List<String> images) {
        this(role, content, images, List.of(), null);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage(MessageRole.USER, content);
    }

    public static ChatMessage user(String content, List<String> images) {
        return new ChatMessage(MessageRole.USER, content, images);
    }

    public static ChatMessage assistant(String content) {
        return new ChatMessage(MessageRole.ASSISTANT, content);
    }

    /** An assistant message that requested one or more native tool calls. */
    public static ChatMessage assistant(String content, List<ToolCallSpec> toolCalls) {
        return new ChatMessage(MessageRole.ASSISTANT, content, List.of(), toolCalls, null);
    }

    /** A tool result bound to the originating call id (native function calling). */
    public static ChatMessage tool(String toolCallId, String result) {
        return new ChatMessage(MessageRole.TOOL, result, List.of(), List.of(), toolCallId);
    }

    public static ChatMessage system(String content) {
        return new ChatMessage(MessageRole.SYSTEM, content);
    }

    public boolean hasImages() {
        return !images.isEmpty();
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
