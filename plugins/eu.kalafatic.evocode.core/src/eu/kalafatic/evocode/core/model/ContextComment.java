package eu.kalafatic.evocode.core.model;

import java.util.Objects;

/**
 * A user-authored comment anchored to an exact text selection (normally through a
 * {@link ContextQuote}). Comments are independently identifiable and never merged into
 * the ordinary prompt text.
 */
public record ContextComment(
        String id,
        String text,
        String quoteId,
        String sourceMessageId,
        String selectedText,
        long order
) {

    public ContextComment {
        Objects.requireNonNull(id, "id");
        text = text == null ? "" : text;
        quoteId = quoteId == null ? "" : quoteId;
        sourceMessageId = sourceMessageId == null ? "" : sourceMessageId;
        selectedText = selectedText == null ? "" : selectedText;
    }

    /** True when the comment carries actual user-authored text. */
    public boolean valid() {
        return !text.isBlank();
    }

    /** True when the comment is anchored to a quote. */
    public boolean anchoredToQuote() {
        return !quoteId.isBlank();
    }
}
