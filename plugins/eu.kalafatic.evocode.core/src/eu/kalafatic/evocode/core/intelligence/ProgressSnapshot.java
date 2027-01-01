package eu.kalafatic.evocode.core.intelligence;

import java.util.List;

/** Structured semantic progress observation for one execution iteration. */
public record ProgressSnapshot(
        String id,
        String sessionId,
        int sequence,
        String workspaceFingerprint,
        String buildStatus,
        String testStatus,
        String evaluationVerdict,
        String findingsHash,
        int planRevision,
        List<String> signals,
        int noProgressCount,
        String action,
        String rationale,
        long createdAtEpochMs
) {
    public static final String ACTION_CONTINUE = "CONTINUE";
    public static final String ACTION_CHANGE_STRATEGY = "CHANGE_STRATEGY";
    public static final String ACTION_REPLAN = "REPLAN";
    public static final String ACTION_ASK_USER = "ASK_USER";
    public static final String ACTION_GENERATE_ALTERNATIVES = "GENERATE_ALTERNATIVES";
    public static final String ACTION_STOP = "STOP";
    public static final String ACTION_REPORT_BLOCKER = "REPORT_BLOCKER";

    public ProgressSnapshot {
        id = id == null ? "" : id;
        sessionId = sessionId == null ? "" : sessionId;
        workspaceFingerprint = workspaceFingerprint == null ? "" : workspaceFingerprint;
        buildStatus = buildStatus == null ? "UNKNOWN" : buildStatus;
        testStatus = testStatus == null ? "UNKNOWN" : testStatus;
        evaluationVerdict = evaluationVerdict == null ? "" : evaluationVerdict;
        findingsHash = findingsHash == null ? "" : findingsHash;
        signals = signals == null ? List.of() : List.copyOf(signals);
        noProgressCount = Math.max(0, noProgressCount);
        action = action == null || action.isBlank() ? ACTION_CONTINUE : action;
        rationale = rationale == null ? "" : rationale;
    }
}
