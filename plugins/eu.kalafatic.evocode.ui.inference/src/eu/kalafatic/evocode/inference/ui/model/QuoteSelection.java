package eu.kalafatic.evocode.inference.ui.model;

/**
 * An exact text selection quoted from a rendered message. The presentation layer owns
 * this small DTO so the inference UI bundle stays independent of the EVO-Code core model;
 * products map it onto their canonical structured-input contract.
 */
public record QuoteSelection(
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
    public QuoteSelection {
        text = text == null ? "" : text;
        sourceType = sourceType == null || sourceType.isBlank() ? "message" : sourceType;
        sourceMessageId = sourceMessageId == null ? "" : sourceMessageId;
        contextBefore = contextBefore == null ? "" : contextBefore;
        contextAfter = contextAfter == null ? "" : contextAfter;
    }

    public boolean valid() {
        return !text.isBlank();
    }
}
