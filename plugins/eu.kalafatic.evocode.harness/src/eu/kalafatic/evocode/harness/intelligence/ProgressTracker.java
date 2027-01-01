package eu.kalafatic.evocode.harness.intelligence;

import eu.kalafatic.evocode.core.intelligence.ProgressSnapshot;
import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.model.ChangeSet;
import eu.kalafatic.evocode.core.model.FileChange;
import eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService;
import eu.kalafatic.evocode.core.service.BuildResultService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Semantic progress intelligence over existing tool/build/change/evaluation evidence.
 * Syntactic loop detection remains in ToolLoopGuard; this tracker distinguishes real
 * state changes (source/build/test/evidence/plan) from mere activity volume.
 */
public final class ProgressTracker {

    /** Computes a deterministic fingerprint of current changes/workspace state. */
    public String workspaceFingerprint(String workspaceId, List<ChangeSet> changes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (workspaceId != null) {
                digest.update(workspaceId.getBytes(StandardCharsets.UTF_8));
            }
            if (changes != null) {
                for (ChangeSet cs : changes) {
                    digest.update(String.valueOf(cs.version()).getBytes(StandardCharsets.UTF_8));
                    for (FileChange file : cs.files()) {
                        digest.update(file.path().getBytes(StandardCharsets.UTF_8));
                        digest.update(String.valueOf(file.status()).getBytes(StandardCharsets.UTF_8));
                        if (file.diff() != null) {
                            digest.update(file.diff().getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            }
            return java.util.HexFormat.of().formatHex(digest.digest()).substring(0, 24);
        } catch (Exception e) {
            return Integer.toHexString((workspaceId + "|" + (changes == null ? 0 : changes.size())).hashCode());
        }
    }

    /** Latest status per kind; a later failure supersedes an earlier success. */
    public Map<String, String> buildTestStatus(BuildResultService service, String sessionId) {
        Map<String, String> latest = new LinkedHashMap<>();
        if (service == null) {
            return latest;
        }
        try {
            List<BuildResult> results = service.listBySession(sessionId);
            for (BuildResult r : results) {
                String key = r.repositoryId() + "|" + r.kind() + "|"
                        + (r.command() == null ? "" : r.command());
                latest.remove(key);
                latest.put(key, r.outcome());
            }
        } catch (RuntimeException ignored) {
            // evidence unavailable: status remains unknown, never fabricated
        }
        String build = "UNKNOWN";
        String test = "UNKNOWN";
        boolean anyBuild = false;
        boolean anyTest = false;
        for (Map.Entry<String, String> e : latest.entrySet()) {
            if (e.getKey().contains("|BUILD|")) {
                anyBuild = true;
                build = worst(build, e.getValue());
            } else if (e.getKey().contains("|TEST|")) {
                anyTest = true;
                test = worst(test, e.getValue());
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        out.put("build", anyBuild ? build : "UNKNOWN");
        out.put("test", anyTest ? test : "UNKNOWN");
        return out;
    }

    private static String worst(String current, String next) {
        if ("FAILED".equals(current) || "TIMED_OUT".equals(current)
                || "CANCELLED".equals(current)) {
            return current;
        }
        if ("FAILED".equals(next) || "TIMED_OUT".equals(next) || "CANCELLED".equals(next)) {
            return next;
        }
        if ("SUCCESS".equals(next)) {
            return "SUCCESS";
        }
        return current;
    }

    /** Records one semantic snapshot and derives a progress/adaptation recommendation. */
    public ProgressSnapshot record(AdaptiveIntelligenceService store, String sessionId,
                                   List<ChangeSet> changes, BuildResultService buildService,
                                   String evaluationVerdict, String findings,
                                   int planRevision, boolean accepted,
                                   boolean failure, int stagnationThreshold,
                                   String workspaceId) {
        List<ProgressSnapshot> previous = store == null ? List.of()
                : store.progress(sessionId);
        ProgressSnapshot prev = previous.isEmpty() ? null : previous.get(previous.size() - 1);
        int sequence = prev == null ? 1 : prev.sequence() + 1;
        String fingerprint = workspaceFingerprint(workspaceId, changes);
        Map<String, String> statuses = buildTestStatus(buildService, sessionId);
        String build = statuses.getOrDefault("build", "UNKNOWN");
        String test = statuses.getOrDefault("test", "UNKNOWN");
        String findingsHash = hash(findings == null ? "" : findings);

        List<String> signals = new ArrayList<>();
        boolean meaningful = false;
        if (prev == null) {
            signals.add("INITIAL_STATE");
            if (!"UNKNOWN".equals(build)) signals.add("BUILD_STATUS_" + build);
            if (!"UNKNOWN".equals(test)) signals.add("TEST_STATUS_" + test);
            meaningful = true;
        } else {
            if (!fingerprint.equals(prev.workspaceFingerprint())) {
                signals.add("SOURCE_CHANGED");
                meaningful = true;
            }
            if (!build.equals(prev.buildStatus())) {
                signals.add("BUILD_STATUS_CHANGED");
                if ("SUCCESS".equals(build) && !"SUCCESS".equals(prev.buildStatus())) {
                    signals.add("BUILD_STATUS_IMPROVED");
                }
                meaningful = true;
            }
            if (!test.equals(prev.testStatus())) {
                signals.add("TEST_STATUS_CHANGED");
                if ("SUCCESS".equals(test) && !"SUCCESS".equals(prev.testStatus())) {
                    signals.add("TEST_RESULT_IMPROVED");
                }
                meaningful = true;
            }
            if (evaluationVerdict != null && !evaluationVerdict.equals(prev.evaluationVerdict())) {
                signals.add("EVALUATION_VERDICT_CHANGED");
                meaningful = true;
            }
            if (planRevision > prev.planRevision()) {
                signals.add("PLAN_REVISED");
                meaningful = true;
            }
            if (!meaningful) {
                signals.add("NO_PROGRESS");
            }
        }
        int noProgress = meaningful ? 0 : (prev == null ? 0 : prev.noProgressCount() + 1);
        String action;
        String rationale;
        if (accepted) {
            action = ProgressSnapshot.ACTION_STOP;
            rationale = "Verified acceptance criteria satisfied; stop further iteration.";
        } else if (noProgress >= stagnationThreshold) {
            action = ProgressSnapshot.ACTION_CHANGE_STRATEGY;
            rationale = "No meaningful source/build/test/evidence progress across "
                    + noProgress + " observation(s); change strategy or replan.";
        } else if (failure) {
            action = ProgressSnapshot.ACTION_REPLAN;
            rationale = "Execution/evaluation failure requires recovery or replanning.";
        } else {
            action = ProgressSnapshot.ACTION_CONTINUE;
            rationale = "Meaningful state change or remaining budget supports continuation.";
        }
        ProgressSnapshot snapshot = new ProgressSnapshot(UUID.randomUUID().toString(),
                sessionId == null ? "" : sessionId, sequence, fingerprint, build, test,
                evaluationVerdict == null ? "" : evaluationVerdict, findingsHash,
                planRevision, List.copyOf(signals), noProgress, action, rationale,
                System.currentTimeMillis());
        if (store != null) {
            store.saveProgress(snapshot);
        }
        return snapshot;
    }

    private static String hash(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                    digest.digest(text.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
