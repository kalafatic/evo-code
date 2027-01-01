package eu.kalafatic.evocode.core.intelligence;

/** Structured clarification question or unresolved information gap. */
public record OpenQuestionSpec(
        String id,
        String question,
        String reason,
        boolean blocking,
        boolean discoverableByHarness,
        String status,
        String answer
) {
    public OpenQuestionSpec {
        id = id == null ? "" : id;
        question = question == null ? "" : question;
        reason = reason == null ? "" : reason;
        status = status == null || status.isBlank() ? "OPEN" : status;
        answer = answer == null ? "" : answer;
    }
}
