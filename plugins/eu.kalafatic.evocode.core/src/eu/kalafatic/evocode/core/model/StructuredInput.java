package eu.kalafatic.evocode.core.model;

import java.util.List;

/**
 * One logical user turn: the main prompt text plus every contextual element the user
 * queued before submission.
 *
 * <p>This is the canonical representation shared by the HTTP API, the harness context
 * assembly and the persistence layer. The model-facing text is always generated from
 * this structure by {@link StructuredInputAssembler}; the structure itself is persisted
 * with the conversation so that source references survive reloads, retries and
 * delegation.</p>
 */
public record StructuredInput(
        String text,
        List<ContentAttachment> attachments,
        List<ContextQuote> quotes,
        List<ContextComment> comments
) {

    public StructuredInput {
        text = text == null ? "" : text;
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        quotes = quotes == null ? List.of() : List.copyOf(quotes);
        comments = comments == null ? List.of() : List.copyOf(comments);
    }

    /** Empty structured input (no prompt, no context). */
    public static StructuredInput empty() {
        return new StructuredInput("", List.of(), List.of(), List.of());
    }

    /** Plain-text convenience form (backward-compatible chat submission). */
    public static StructuredInput text(String text) {
        return new StructuredInput(text, List.of(), List.of(), List.of());
    }

    /** True when any contextual element is present. */
    public boolean hasContext() {
        return !attachments.isEmpty() || !quotes.isEmpty() || !comments.isEmpty();
    }

    /** True when nothing at all would be submitted. */
    public boolean isEmpty() {
        return text.isBlank() && !hasContext();
    }

    /** True when the user supplied an ordinary prompt text. */
    public boolean hasText() {
        return !text.isBlank();
    }
}
