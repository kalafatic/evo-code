package eu.kalafatic.evocode.inference.ui.model;

/**
 * A user-authored comment anchored to an exact text selection. Comments remain
 * independently identifiable; they are never merged into the prompt text.
 */
public record AnchoredComment(
        String id,
        String text,
        String quoteId,
        String sourceMessageId,
        String selectedText,
        long order
) {
    public AnchoredComment {
        text = text == null ? "" : text;
        quoteId = quoteId == null ? "" : quoteId;
        sourceMessageId = sourceMessageId == null ? "" : sourceMessageId;
        selectedText = selectedText == null ? "" : selectedText;
    }

    public boolean valid() {
        return !text.isBlank();
    }
}
