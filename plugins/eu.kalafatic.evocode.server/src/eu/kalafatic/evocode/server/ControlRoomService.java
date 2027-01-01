package eu.kalafatic.evocode.server;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.core.model.AgentRun;
import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.Delegation;
import eu.kalafatic.evocode.core.model.ExecutionState;
import eu.kalafatic.evocode.core.model.ModelPerformance;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.service.BuildResultService;
import eu.kalafatic.evocode.core.service.CandidateService;
import eu.kalafatic.evocode.core.service.DelegationService;
import eu.kalafatic.evocode.core.service.ExecutionAuditService;
import eu.kalafatic.evocode.core.service.ExperienceService;
import eu.kalafatic.evocode.core.service.ModelPerformanceService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Read-only runtime observability for the Control Room. Aggregates live counts and derives
 * health and bottleneck signals from actual runtime services and durable records — never
 * from placeholder data. This is observational only: no command, cancellation or process
 * control is exposed here.
 */
public final class ControlRoomService {

    /** Explicit health states. */
    public static final String HEALTHY = "HEALTHY";
    public static final String DEGRADED = "DEGRADED";
    public static final String WARNING = "WARNING";
    public static final String CRITICAL = "CRITICAL";
    public static final String OFFLINE = "OFFLINE";
    public static final String UNKNOWN = "UNKNOWN";

    /** Aggregated health snapshot with the reasons for any non-healthy state. */
    public record Health(String state, int activeSessions, int activeAgents,
                         int activeDelegations, int activeRounds,
                         int implementingCandidates, int evaluatingCandidates,
                         int runningProcesses, int failedSessions, int usableProviders,
                         List<String> explanations) {
    }

    /** A detected bottleneck with evidence and a suggested action. */
    public record Bottleneck(String severity, String component, String evidence,
                             String impact, String action) {
    }

    private final Supplier<SessionService> sessionSupplier;
    private final Supplier<WorkspaceService> workspaceSupplier;
    private final Supplier<ExecutionAuditService> auditSupplier;
    private final Supplier<DelegationService> delegationSupplier;
    private final Supplier<CandidateService> candidateSupplier;
    private final Supplier<ExperienceService> experienceSupplier;
    private final Supplier<ModelPerformanceService> performanceSupplier;
    private final Supplier<BuildResultService> buildSupplier;
    private final ProviderRegistry providers;
    private Supplier<eu.kalafatic.evocode.persistence.events.EventLog> eventLogSupplier = () -> null;
    private Supplier<eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService>
            intelligenceSupplier = () -> null;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    public ControlRoomService(Supplier<SessionService> sessionSupplier,
                              Supplier<WorkspaceService> workspaceSupplier,
                              Supplier<ExecutionAuditService> auditSupplier,
                              Supplier<DelegationService> delegationSupplier,
                              Supplier<CandidateService> candidateSupplier,
                              Supplier<ExperienceService> experienceSupplier,
                              Supplier<ModelPerformanceService> performanceSupplier,
                              Supplier<BuildResultService> buildSupplier,
                              ProviderRegistry providers) {
        this.sessionSupplier = nullSafe(sessionSupplier);
        this.workspaceSupplier = nullSafe(workspaceSupplier);
        this.auditSupplier = nullSafe(auditSupplier);
        this.delegationSupplier = nullSafe(delegationSupplier);
        this.candidateSupplier = nullSafe(candidateSupplier);
        this.experienceSupplier = nullSafe(experienceSupplier);
        this.performanceSupplier = nullSafe(performanceSupplier);
        this.buildSupplier = nullSafe(buildSupplier);
        this.providers = providers;
    }

    /** Injects the durable event log for the unified timeline view. */
    public void setEventLogSupplier(
            Supplier<eu.kalafatic.evocode.persistence.events.EventLog> eventLogSupplier) {
        this.eventLogSupplier = eventLogSupplier == null ? () -> null : eventLogSupplier;
    }

    /** Injects the durable adaptive-intelligence store for strategy/budget readouts. */
    public void setIntelligenceSupplier(Supplier<
            eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService> supplier) {
        this.intelligenceSupplier = supplier == null ? () -> null : supplier;
    }

    /**
     * Renders the unified adaptive-harness decision record per session: strategy, task
     * class, evolution pressure, opportunity score, exploration budget/stop reason, plan
     * revisions, hypotheses, progress and candidate count. Read-only observability.
     */
    public String adaptiveIntelligenceJson() {
        ArrayNode array = mapper.createArrayNode();
        var intelligence = intelligenceSupplier.get();
        SessionService sessions = sessionSupplier.get();
        WorkspaceService workspaces = workspaceSupplier.get();
        if (intelligence == null || sessions == null || workspaces == null) {
            return write(array);
        }
        CandidateService candidates = candidateSupplier.get();
        int emitted = 0;
        java.util.List<Session> all = new ArrayList<>();
        for (var ws : workspaces.listWorkspaces()) {
            all.addAll(sessions.listSessions(ws.id()));
        }
        all.sort(java.util.Comparator.comparing(Session::getCreatedAt).reversed());
        for (Session s : all) {
            if (emitted >= 25) {
                break;
            }
            var decisions = intelligence.strategyDecisions(s.getId());
            var budget = intelligence.latestBudget(s.getId()).orElse(null);
            var intent = intelligence.latestIntent(s.getId()).orElse(null);
            var revisions = intelligence.planRevisions(s.getId());
            var hypotheses = intelligence.hypotheses(s.getId());
            var progress = intelligence.progress(s.getId());
            if (decisions.isEmpty() && budget == null && revisions.isEmpty()) {
                continue;
            }
            ObjectNode node = array.addObject();
            node.put("sessionId", s.getId());
            node.put("title", s.getTitle() == null ? "" : s.getTitle());
            node.put("state", s.getState().name());
            if (intent != null) {
                node.put("objective", intent.objective());
                node.put("taskClass", intent.taskClass());
                node.put("intentStatus", intent.status());
                node.put("complexity", intent.complexity());
                node.put("ambiguity", intent.ambiguity());
            }
            if (!decisions.isEmpty()) {
                var latest = decisions.get(decisions.size() - 1);
                node.put("strategy", latest.strategy().name());
                node.put("evolutionPressure", latest.evolutionPressure());
                node.put("opportunityScore", latest.opportunityScore());
                node.put("reason", latest.reason());
                node.put("planSummary", latest.planSummary());
                node.put("decisionCount", decisions.size());
            }
            if (budget != null) {
                node.put("budgetStatus", budget.status());
                node.put("stopReason", budget.stopReason());
                node.put("maxCandidates", budget.maxCandidates());
                node.put("usedCandidates", budget.usedCandidates());
                node.put("maxModelRequests", budget.maxModelRequests());
                node.put("usedModelRequests", budget.usedModelRequests());
                node.put("maxTokens", budget.maxTokens());
                node.put("usedTokens", budget.usedTokens());
                node.put("maxElapsedSeconds", budget.maxElapsedSeconds());
                node.put("usedElapsedSeconds", budget.usedElapsedSeconds());
            }
            node.put("planRevisions", revisions.size());
            if (!revisions.isEmpty()) {
                node.put("latestPlanReason", revisions.get(revisions.size() - 1).reason());
                node.put("latestPlan", revisions.get(revisions.size() - 1).planJson());
            }
            node.put("hypotheses", hypotheses.size());
            node.put("progressSnapshots", progress.size());
            if (!progress.isEmpty()) {
                node.put("latestProgressAction", progress.get(progress.size() - 1).action());
                node.put("latestProgressNoProgress",
                        progress.get(progress.size() - 1).noProgressCount());
            }
            node.put("candidateCount", candidates == null ? 0
                    : candidates.listBySession(s.getId()).size());
            emitted++;
        }
        return write(array);
    }

    /** Computes the health snapshot from actual runtime evidence. */
    public Health health() {
        List<String> explanations = new ArrayList<>();
        int activeSessions = 0;
        int failedSessions = 0;
        int activeAgents = 0;
        int activeDelegations = 0;
        int runningProcesses = 0;
        int implementingCandidates = 0;
        int evaluatingCandidates = 0;
        int activeRounds = 0;
        int failedBuilds = 0;
        int failedDelegations = 0;

        SessionService sessions = sessionSupplier.get();
        WorkspaceService workspaces = workspaceSupplier.get();
        if (sessions != null && workspaces != null) {
            for (var ws : workspaces.listWorkspaces()) {
                for (Session s : sessions.listSessions(ws.id())) {
                    if (s.getState() == SessionState.RUNNING) {
                        activeSessions++;
                    } else if (s.getState() == SessionState.FAILED) {
                        failedSessions++;
                    }
                }
            }
        }
        ExecutionAuditService audit = auditSupplier.get();
        if (sessions != null && workspaces != null && audit != null) {
            for (var ws : workspaces.listWorkspaces()) {
                for (Session s : sessions.listSessions(ws.id())) {
                    for (AgentRun run : audit.runsOf(s.getId())) {
                        if (run.state() == ExecutionState.RUNNING) {
                            activeAgents++;
                        }
                    }
                    for (var pe : audit.processExecutionsOf(s.getId())) {
                        if ("RUNNING".equals(pe.state())) {
                            runningProcesses++;
                        }
                    }
                }
            }
        }
        DelegationService delegations = delegationSupplier.get();
        if (sessions != null && workspaces != null && delegations != null) {
            for (var ws : workspaces.listWorkspaces()) {
                for (Session s : sessions.listSessions(ws.id())) {
                    for (Delegation d : delegations.listBySession(s.getId())) {
                        if (Delegation.RUNNING.equals(d.state())
                                || Delegation.QUEUED.equals(d.state())) {
                            activeDelegations++;
                        } else if (Delegation.FAILED.equals(d.state())) {
                            failedDelegations++;
                        }
                    }
                }
            }
        }
        CandidateService candidates = candidateSupplier.get();
        if (sessions != null && workspaces != null && candidates != null) {
            for (var ws : workspaces.listWorkspaces()) {
                for (Session s : sessions.listSessions(ws.id())) {
                    for (Candidate c : candidates.listBySession(s.getId())) {
                        if (Candidate.IMPLEMENTING.equals(c.state())) {
                            implementingCandidates++;
                        } else if (Candidate.EVALUATED.equals(c.state())) {
                            evaluatingCandidates++;
                        }
                        activeRounds = Math.max(activeRounds, c.round());
                    }
                }
            }
        }
        BuildResultService builds = buildSupplier.get();
        if (sessions != null && workspaces != null && builds != null) {
            for (var ws : workspaces.listWorkspaces()) {
                for (Session s : sessions.listSessions(ws.id())) {
                    for (BuildResult b : builds.listBySession(s.getId())) {
                        if (!"SUCCESS".equals(b.outcome()) && !"PASS".equals(b.outcome())) {
                            failedBuilds++;
                        }
                    }
                }
            }
        }

        int usableProviders = countUsableProviders();
        if (failedSessions > 0) {
            explanations.add(failedSessions + " failed session(s)");
        }
        if (failedDelegations > 0) {
            explanations.add(failedDelegations + " failed delegation(s)");
        }
        if (failedBuilds > 0) {
            explanations.add(failedBuilds + " failed build/test result(s)");
        }

        String state;
        if (providers != null && providers.providers().isEmpty()) {
            state = UNKNOWN;
            explanations.add("no providers registered");
        } else if (providers != null && usableProviders == 0) {
            state = OFFLINE;
            explanations.add("no provider reachable");
        } else if (failedSessions > 0 || failedDelegations > 0) {
            state = DEGRADED;
        } else if (failedBuilds > 0) {
            state = WARNING;
        } else {
            state = HEALTHY;
        }

        return new Health(state, activeSessions, activeAgents, activeDelegations,
                activeRounds, implementingCandidates, evaluatingCandidates,
                runningProcesses, failedSessions, usableProviders,
                List.copyOf(explanations));
    }

    private int countUsableProviders() {
        if (providers == null) {
            return 0;
        }
        int usable = 0;
        for (var provider : providers.providers()) {
            try {
                if (provider.testConnection().success()) {
                    usable++;
                }
            } catch (RuntimeException e) {
                // provider probe failed → not usable
            }
        }
        return usable;
    }

    /** Detects bottlenecks from observed runtime records (measured facts vs inference). */
    public List<Bottleneck> bottlenecks() {
        List<Bottleneck> result = new ArrayList<>();
        ModelPerformanceService performance = performanceSupplier.get();
        if (performance != null && providers != null) {
            for (var provider : providers.providers()) {
                for (var model : provider.listModels()) {
                    List<ModelPerformance> samples = performance.recent(provider.providerId(),
                            model.id(), 10);
                    if (samples.size() < 3) {
                        continue;
                    }
                    long failures = samples.stream().filter(s -> !s.success()).count();
                    double failureRate = (double) failures / samples.size();
                    double avgMs = samples.stream().mapToLong(ModelPerformance::durationMs)
                            .average().orElse(0);
                    if (failureRate >= 0.5) {
                        result.add(new Bottleneck("HIGH", "model " + model.id(),
                                (int) (failureRate * 100) + "% failure over " + samples.size()
                                        + " recent runs",
                                "unreliable inference", "select a more reliable model or "
                                        + "investigate the provider"));
                    } else if (avgMs > 60_000) {
                        result.add(new Bottleneck("MEDIUM", "model " + model.id(),
                                "average duration " + Math.round(avgMs) + " ms",
                                "slow inference", "consider a faster model or provider"));
                    }
                }
            }
        }
        return result;
    }

    /** Renders the health snapshot as JSON for the dashboard. */
    public String healthJson() {
        Health h = health();
        ObjectNode node = mapper.createObjectNode();
        node.put("state", h.state());
        node.put("activeSessions", h.activeSessions());
        node.put("activeAgents", h.activeAgents());
        node.put("activeDelegations", h.activeDelegations());
        node.put("activeRounds", h.activeRounds());
        node.put("implementingCandidates", h.implementingCandidates());
        node.put("evaluatingCandidates", h.evaluatingCandidates());
        node.put("runningProcesses", h.runningProcesses());
        node.put("failedSessions", h.failedSessions());
        node.put("usableProviders", h.usableProviders());
        ArrayNode explanations = node.putArray("explanations");
        h.explanations().forEach(explanations::add);
        return write(node);
    }

    /** Renders detected bottlenecks as JSON. */
    public String bottlenecksJson() {
        ArrayNode array = mapper.createArrayNode();
        for (Bottleneck b : bottlenecks()) {
            ObjectNode node = array.addObject();
            node.put("severity", b.severity());
            node.put("component", b.component());
            node.put("evidence", b.evidence());
            node.put("impact", b.impact());
            node.put("action", b.action());
        }
        return write(array);
    }

    /** Renders the candidate lineage as JSON (parent/child, per round). */
    public String candidatesJson() {
        ArrayNode array = mapper.createArrayNode();
        CandidateService candidates = candidateSupplier.get();
        SessionService sessions = sessionSupplier.get();
        WorkspaceService workspaces = workspaceSupplier.get();
        if (candidates == null || sessions == null || workspaces == null) {
            return write(array);
        }
        for (var ws : workspaces.listWorkspaces()) {
            for (Session s : sessions.listSessions(ws.id())) {
                for (Candidate c : candidates.listBySession(s.getId())) {
                    ObjectNode node = array.addObject();
                    node.put("id", c.id());
                    node.put("sessionId", c.sessionId());
                    node.put("round", c.round());
                    node.put("parentCandidateId", c.parentCandidateId() != null
                            ? c.parentCandidateId() : "");
                    node.set("parentCandidateIds", parseJson(c.parentCandidateIdsJson()));
                    node.put("strategyId", c.strategyId() != null ? c.strategyId() : "");
                    node.put("title", c.title() != null ? c.title() : "");
                    node.put("approach", c.approach());
                    node.put("state", c.state());
                    node.put("evaluation", c.evaluation());
                    node.put("generation", c.generation());
                    node.put("acceptanceStatus", c.acceptanceStatus() != null
                            ? c.acceptanceStatus() : "");
                    node.set("fitness", parseJson(c.fitnessJson()));
                    node.set("genome", parseJson(c.genomeJson()));
                    node.set("lineage", parseJson(c.lineageHistoryJson()));
                    node.set("resourceConsumption", parseJson(c.resourceConsumptionJson()));
                    node.set("experimentConfig", parseJson(c.experimentConfigJson()));
                }
            }
        }
        return write(array);
    }

    private com.fasterxml.jackson.databind.JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return mapper.nullNode();
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = mapper.readTree(raw);
            return node == null ? mapper.nullNode() : node;
        } catch (Exception e) {
            return mapper.getNodeFactory().textNode(raw);
        }
    }

    /** Renders experience-memory evidence (provenance, confidence, kind) as JSON. */
    public String experienceJson() {
        ArrayNode array = mapper.createArrayNode();
        ExperienceService experience = experienceSupplier.get();
        if (experience == null) {
            return write(array);
        }
        for (var e : experience.list(null)) {
            ObjectNode node = array.addObject();
            node.put("id", e.id());
            node.put("kind", e.kind());
            node.put("key", e.key());
            node.put("success", e.success());
            node.put("verified", e.verified());
            node.put("confidence", e.confidence());
            node.put("provenance", e.provenance());
        }
        return write(array);
    }

    /** Renders the agent organization (agent nodes + parent/child delegation links). */
    public String agentsJson() {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode agents = root.putArray("agents");
        ArrayNode links = root.putArray("links");
        ExecutionAuditService audit = auditSupplier.get();
        SessionService sessions = sessionSupplier.get();
        WorkspaceService workspaces = workspaceSupplier.get();
        if (audit != null && sessions != null && workspaces != null) {
            for (var ws : workspaces.listWorkspaces()) {
                for (Session s : sessions.listSessions(ws.id())) {
                    for (AgentRun run : audit.runsOf(s.getId())) {
                        ObjectNode node = agents.addObject();
                        node.put("runId", run.id());
                        node.put("sessionId", run.sessionId());
                        node.put("role", run.role().name());
                        node.put("providerId", run.providerId() != null ? run.providerId() : "");
                        node.put("modelId", run.modelId() != null ? run.modelId() : "");
                        node.put("state", run.state().name());
                        node.put("startedAt", run.startedAt() != null
                                ? run.startedAt().toString() : "");
                        long duration = (run.completedAt() != null && run.startedAt() != null)
                                ? java.time.Duration.between(run.startedAt(), run.completedAt())
                                        .toMillis() : -1;
                        node.put("durationMs", duration);
                        node.put("summary", run.summary() != null ? run.summary() : "");
                    }
                }
            }
        }
        DelegationService delegations = delegationSupplier.get();
        if (delegations != null && sessions != null && workspaces != null) {
            for (var ws : workspaces.listWorkspaces()) {
                for (Session s : sessions.listSessions(ws.id())) {
                    for (Delegation d : delegations.listBySession(s.getId())) {
                        if (d.parentAgentRunId() != null && d.agentRunId() != null) {
                            ObjectNode link = links.addObject();
                            link.put("parent", d.parentAgentRunId());
                            link.put("child", d.agentRunId());
                            link.put("role", d.role() != null ? d.role() : "");
                            link.put("state", d.state());
                        }
                    }
                }
            }
        }
        return write(root);
    }

    /** Renders build/test quality evidence (measured, not invented). */
    public String qualityJson() {
        ObjectNode root = mapper.createObjectNode();
        BuildResultService builds = buildSupplier.get();
        SessionService sessions = sessionSupplier.get();
        WorkspaceService workspaces = workspaceSupplier.get();
        if (builds == null || sessions == null || workspaces == null) {
            root.put("available", false);
            return write(root);
        }
        int total = 0;
        int passed = 0;
        int failed = 0;
        String latestOutcome = "";
        String latestKind = "";
        long totalDuration = 0;
        int durationCount = 0;
        for (var ws : workspaces.listWorkspaces()) {
            for (Session s : sessions.listSessions(ws.id())) {
                for (BuildResult b : builds.listBySession(s.getId())) {
                    total++;
                    boolean ok = "SUCCESS".equals(b.outcome()) || "PASS".equals(b.outcome());
                    if (ok) {
                        passed++;
                    } else {
                        failed++;
                    }
                    if (b.startedAt() != null && b.completedAt() != null) {
                        totalDuration += java.time.Duration
                                .between(b.startedAt(), b.completedAt()).toMillis();
                        durationCount++;
                    }
                    latestKind = b.kind() != null ? b.kind() : "";
                    latestOutcome = b.outcome() != null ? b.outcome() : "";
                }
            }
        }
        root.put("available", true);
        root.put("total", total);
        root.put("passed", passed);
        root.put("failed", failed);
        root.put("latestKind", latestKind);
        root.put("latestOutcome", latestOutcome);
        root.put("avgDurationMs", durationCount > 0 ? totalDuration / durationCount : 0);
        return write(root);
    }

    /** Renders per-model performance (measured from ModelPerformance records). */
    public String performanceJson() {
        ArrayNode array = mapper.createArrayNode();
        ModelPerformanceService performance = performanceSupplier.get();
        if (performance == null || providers == null) {
            return write(array);
        }
        for (var provider : providers.providers()) {
            for (var model : provider.listModels()) {
                List<ModelPerformance> samples = performance.recent(provider.providerId(),
                        model.id(), 20);
                if (samples.isEmpty()) {
                    continue;
                }
                long failures = samples.stream().filter(s -> !s.success()).count();
                double avgMs = samples.stream().mapToLong(ModelPerformance::durationMs)
                        .average().orElse(0.0);
                ObjectNode node = array.addObject();
                node.put("providerId", provider.providerId());
                node.put("modelId", model.id());
                node.put("samples", samples.size());
                node.put("successRate", 1.0 - (double) failures / samples.size());
                node.put("avgDurationMs", Math.round(avgMs));
            }
        }
        return write(array);
    }

    /** Renders the most recent durable events (global timeline). */
    public String timelineJson(int limit) {
        ArrayNode array = mapper.createArrayNode();
        eu.kalafatic.evocode.persistence.events.EventLog log = eventLogSupplier.get();
        if (log == null) {
            return write(array);
        }
        for (var e : log.recent(limit)) {
            ObjectNode node = array.addObject();
            node.put("sessionId", e.sessionId() != null ? e.sessionId() : "");
            node.put("type", e.type());
            node.put("sequence", e.sequence());
            node.put("timestamp", e.timestamp().toString());
            node.put("data", e.dataJson() != null ? e.dataJson() : "");
        }
        return write(array);
    }

    private static <T> Supplier<T> nullSafe(Supplier<T> supplier) {
        return supplier == null ? () -> null : supplier;
    }

    private String write(com.fasterxml.jackson.databind.JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            return node == null || node.isNull() ? "{}" : "[]";
        }
    }
}
