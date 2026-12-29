package eu.kalafatic.evocode.core.model;

import java.util.Objects;

/**
 * An exact text selection quoted from a source message (or message fragment) and carried
 * as contextual evidence in the next user turn.
 *
 * <p>The selected text is preserved verbatim. Source position is represented by
 * {@code startOffset}/{@code endOffset} into the source message content when known; the
 * surrounding context makes the reference recoverable even when offsets are unavailable
 * (for example after markdown rendering).</p>
 */
public record ContextQuote(
        String id,
        String text,
        String sourceType,
        String sourceMessageId,
        int startOffset,
        int endOffset,
        String contextBefore,
        String contextAfter,
        long order
) {

    public ContextQuote {
        Objects.requireNonNull(id, "id");
        text = text == null ? "" : text;
        sourceType = sourceType == null || sourceType.isBlank() ? "message" : sourceType;
        sourceMessageId = sourceMessageId == null ? "" : sourceMessageId;
        contextBefore = contextBefore == null ? "" : contextBefore;
        contextAfter = contextAfter == null ? "" : contextAfter;
    }

    /** True when the quote has usable selected text. */
    public boolean valid() {
        return !text.isBlank();
    }

    /** True when the quote is anchored to a known source message. */
    public boolean anchored() {
        return !sourceMessageId.isBlank();
    }

    /** True when source offsets describe the selection. */
    public boolean hasOffsets() {
        return startOffset >= 0 && endOffset >= startOffset;
    }
}
