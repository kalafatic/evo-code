package eu.kalafatic.evocode.harness.tool;

import java.util.List;

/** Result of one tool execution. */
public record ToolResult(
        boolean success,
        String output,
        String error,
        List<String> imageAttachments
) {
    public ToolResult {
        output = output == null ? "" : output;
        error = error == null ? "" : error;
        imageAttachments = imageAttachments == null ? List.of()
                : List.copyOf(imageAttachments);
    }

    /** Backward-compatible constructor without image attachments. */
    public ToolResult(boolean success, String output, String error) {
        this(success, output, error, List.of());
    }

    public static ToolResult ok(String output) {
        return new ToolResult(true, output == null ? "" : output, "", List.of());
    }

    public static ToolResult ok(String output, List<String> imageAttachments) {
        return new ToolResult(true, output == null ? "" : output, "", imageAttachments);
    }

    public static ToolResult failure(String error) {
        return new ToolResult(false, "", error == null ? "Tool execution failed" : error,
                List.of());
    }
}
