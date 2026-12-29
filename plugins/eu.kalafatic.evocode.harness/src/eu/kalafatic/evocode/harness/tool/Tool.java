package eu.kalafatic.evocode.harness.tool;

import java.util.Map;

/**
 * EVO-Code tool contract: one executable capability exposed to agents.
 *
 * <p>Tools declare metadata and schemas, report errors, support cancellation where
 * possible, and execute through the {@link ToolContext} only. Tool implementation and
 * agent orchestration are strictly separate.</p>
 */
public interface Tool {

    ToolDefinition definition();

    ToolResult execute(ToolContext context, Map<String, Object> arguments);

    default boolean supportsCancellation() {
        return false;
    }

    /**
     * True when this tool can execute safely for a read-only agent role because its
     * process/filesystem effects are confined by OS-level read-only isolation. Tools
     * that modify workspace files return false and are rejected before execution.
     */
    default boolean supportsReadOnlyExecution() {
        return false;
    }

    /** Requests cancellation of a running invocation (best effort). */
    default void cancel() {
    }

    /**
     * Returns an audit/event-safe copy of the arguments for persistence and logging.
     * Tools that accept secrets (for example desktop text entry marked sensitive) override
     * this to redact sensitive fields; execution still receives the original arguments.
     */
    default Map<String, Object> redactArgumentsForAudit(Map<String, Object> arguments) {
        return arguments;
    }
}
