package eu.kalafatic.dcode.config.provider;

import eu.kalafatic.dcode.core.model.MessageRole;

import java.util.List;
import java.util.Objects;

/**
 * One chat message in a completion request. The optional {@code images} list carries
 * base64 data URLs for providers with image-input support; text-only providers ignore it.
 */
public record ChatMessage(
        MessageRole role,
        String content,
        List<String> images
) {
    public ChatMessage {
        Objects.requireNonNull(role, "role");
        content = content == null ? "" : content;
        images = images == null ? List.of() : List.copyOf(images);
    }

    public ChatMessage(MessageRole role, String content) {
        this(role, content, List.of());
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

    public static ChatMessage system(String content) {
        return new ChatMessage(MessageRole.SYSTEM, content);
    }

    public boolean hasImages() {
        return !images.isEmpty();
    }
}
