package eu.kalafatic.evocode.harness.eto;

import eu.kalafatic.evocode.core.eto.EtoTask;

import java.util.Locale;

/** Failure classification and bounded retry policy for ETO. */
public final class EtoRecoveryPolicy {

    public enum FailureType {
        BUILD_OR_COMPILE,
        TEST_FAILURE,
        RESOURCE_FAILURE,
        TOOL_UNAVAILABLE,
        PROVIDER_FAILURE,
        TIMEOUT,
        NETWORK,
        PERSISTENCE,
        INTERRUPTED,
        INVALID_INPUT,
        UNKNOWN
    }

    public record Decision(FailureType type, boolean retryable, boolean requiresApproval,
                           String reason, int maxAttempts) { }

    public Decision classify(String message, EtoTask task) {
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        boolean destructive = task != null && task.description() != null
                && m.contains("delete") || m.contains("destructive");
        FailureType type;
        if (m.contains("timeout") || m.contains("timed out")) type = FailureType.TIMEOUT;
        else if (m.contains("out of memory") || m.contains("cuda") || m.contains("vram")
                || m.contains("insufficient") || m.contains("resource")) type = FailureType.RESOURCE_FAILURE;
        else if (m.contains("tool") && (m.contains("unavailable") || m.contains("unknown")))
            type = FailureType.TOOL_UNAVAILABLE;
        else if (m.contains("provider") || m.contains("http 5") || m.contains("connection refused")
                || m.contains("inference")) type = FailureType.PROVIDER_FAILURE;
        else if (m.contains("compile") || m.contains("build failed") || m.contains("javac"))
            type = FailureType.BUILD_OR_COMPILE;
        else if (m.contains("test") || m.contains("assert") || m.contains("exit code"))
            type = FailureType.TEST_FAILURE;
        else if (m.contains("network") || m.contains("download")) type = FailureType.NETWORK;
        else if (m.contains("database") || m.contains("sqlite") || m.contains("persist"))
            type = FailureType.PERSISTENCE;
        else if (m.contains("interrupted") || m.contains("restart"))
            type = FailureType.INTERRUPTED;
        else if (m.contains("invalid") || m.contains("required")) type = FailureType.INVALID_INPUT;
        else type = FailureType.UNKNOWN;
        boolean retryable = switch (type) {
            case BUILD_OR_COMPILE, TEST_FAILURE, TIMEOUT, NETWORK, PROVIDER_FAILURE,
                 INTERRUPTED, UNKNOWN -> !destructive;
            default -> false;
        };
        boolean approval = type == FailureType.RESOURCE_FAILURE
                || type == FailureType.TOOL_UNAVAILABLE || destructive;
        int maxAttempts = destructive ? 1 : (type == FailureType.INVALID_INPUT ? 1 : 2);
        return new Decision(type, retryable, approval,
                "classified " + type + (retryable ? " (retryable)" : " (non-retryable)"),
                maxAttempts);
    }
}
