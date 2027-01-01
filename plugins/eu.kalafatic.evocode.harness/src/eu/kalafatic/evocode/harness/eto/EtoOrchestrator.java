package eu.kalafatic.evocode.harness.eto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.core.eto.EtoAcceptanceCriterion;
import eu.kalafatic.evocode.core.eto.EtoClarification;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.eto.EtoRequirementClass;
import eu.kalafatic.evocode.core.eto.EtoResourceLease;
import eu.kalafatic.evocode.core.eto.EtoStage;
import eu.kalafatic.evocode.core.eto.EtoState;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.intelligence.PlanRevision;
import eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.Message;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.service.EtoWorkflowService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Engineering Task Orchestration engine over the existing EVO-Code runtime. It owns the
 * ETO state machine, requirements/clarification gate, discovery, resource-aware planning,
 * task execution through the existing SessionExecutor, verification through the existing
 * ExecutionService, bounded recovery, acceptance and evidence-based delivery report.
 */
public final class EtoOrchestrator {

    private final EtoWorkflowService store;
    private final Supplier<WorkspaceService> workspaceSupplier;
    private final Supplier<SessionService> sessionSupplier;
    private final EventBus eventBus;
    private final EtoRequirementsEngine requirementsEngine = new EtoRequirementsEngine();
    private final EtoPlanner planner = new EtoPlanner();
    private final EtoRecoveryPolicy recoveryPolicy = new EtoRecoveryPolicy();
    private final EtoReportBuilder reportBuilder = new EtoReportBuilder();
    private final EtoResourceManager resources;
    private final EtoDiscoveryEngine discoveryEngine;
    private final EtoTaskExecutor taskExecutor;
    private final EtoVerificationRunner verificationRunner;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Set<String> activeRuns = ConcurrentHashMap.newKeySet();
    private final ExecutorService parallelPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "evo-code-eto-task-parallel");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService workers = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "evo-code-eto-orchestrator");
        t.setDaemon(true);
        return t;
    });
    private final int maxRepairs;
    private Supplier<AdaptiveIntelligenceService> intelligenceSupplier = () -> null;

    /** Injects optional adaptive intelligence persistence for versioned plan revisions. */
    public void setIntelligenceSupplier(Supplier<AdaptiveIntelligenceService> supplier) {
        this.intelligenceSupplier = supplier == null ? () -> null : supplier;
    }

    public EtoOrchestrator(EtoWorkflowService store,
                           Supplier<WorkspaceService> workspaceSupplier,
                           Supplier<SessionService> sessionSupplier,
                           Supplier<SessionExecutor> sessionExecutor,
                           EventBus eventBus,
                           EtoResourceManager resources,
                           EtoTaskExecutor taskExecutor,
                           EtoVerificationRunner verificationRunner) {
        this.store = Objects.requireNonNull(store, "store");
        this.workspaceSupplier = workspaceSupplier == null ? () -> null : workspaceSupplier;
        this.sessionSupplier = sessionSupplier == null ? () -> null : sessionSupplier;
        this.eventBus = eventBus;
        this.resources = Objects.requireNonNull(resources, "resources");
        this.discoveryEngine = new EtoDiscoveryEngine(this.workspaceSupplier,
                () -> resources.toolRegistry(), resources);
        this.taskExecutor = taskExecutor == null
                ? new SessionEtoTaskExecutor(this.sessionSupplier, sessionExecutor,
                Long.getLong("evo-code.eto.taskTimeoutSeconds", 600L))
                : taskExecutor;
        this.verificationRunner = verificationRunner == null
                ? new ProcessEtoVerificationRunner(
                () -> resources.executionService().orElse(null),
                Long.getLong("evo-code.eto.verifyTimeoutSeconds", 300L))
                : verificationRunner;
        this.maxRepairs = Math.max(0, Integer.getInteger("evo-code.eto.maxRepairs", 2));
    }

    /** Backward-friendly constructor used by direct tests (no discovery tool registry). */
    public EtoOrchestrator(EtoWorkflowService store,
                           Supplier<WorkspaceService> workspaceSupplier,
                           Supplier<SessionService> sessionSupplier,
                           EventBus eventBus,
                           EtoResourceManager resources,
                           EtoTaskExecutor taskExecutor,
                           EtoVerificationRunner verificationRunner) {
        this(store, workspaceSupplier, sessionSupplier, () -> null, eventBus, resources,
                taskExecutor, verificationRunner);
    }

    // ------------------------------------------------------------ public API

    public EtoWorkflow createWorkflow(String title, String assignment, String workspaceId,
                                      String providerId, String modelId, boolean autoRun) {
        return createWorkflow(title, assignment, workspaceId, providerId, modelId, autoRun, 0);
    }

    /** Creates a workflow with an explicit user Evolution Pressure (0..100). */
    public EtoWorkflow createWorkflow(String title, String assignment, String workspaceId,
                                      String providerId, String modelId, boolean autoRun,
                                      int evolutionPressure) {
        if (assignment == null || assignment.isBlank()) {
            throw new IllegalArgumentException("ETO assignment must not be blank");
        }
        String id = UUID.randomUUID().toString();
        String effectiveTitle = title == null || title.isBlank()
                ? shorten(assignment.replaceAll("\\s+", " "), 80) : title.trim();
        int pressure = Math.max(0, Math.min(100, evolutionPressure));
        String initialMeta = "{\"evolutionPressure\":" + pressure + "}";
        EtoWorkflow wf = store.createWorkflow(new EtoWorkflow(id, effectiveTitle, assignment,
                workspaceId == null ? "" : workspaceId, "", providerId == null ? "" : providerId,
                modelId == null ? "" : modelId, EtoState.RECEIVED.name(),
                EtoStage.REQUIREMENTS.name(), 0, "", "", "", "", "{}", initialMeta, "{}", "", "", "",
                Instant.now(), Instant.now()));
        publish(id, EvoCodeEventType.ETO_WORKFLOW_CREATED,
                "{\"workflowId\":\"" + id + "\",\"workspaceId\":\"" + escape(wf.workspaceId())
                        + "\"}");
        if (autoRun) {
            startAsync(id);
        }
        return wf;
    }

    public Optional<EtoWorkflow> getWorkflow(String workflowId) {
        return store.getWorkflow(workflowId);
    }

    public List<EtoWorkflow> listWorkflows() {
        return store.listWorkflows();
    }

    public List<EtoRequirement> requirements(String workflowId) {
        return store.requirements(workflowId);
    }

    public List<EtoClarification> clarifications(String workflowId) {
        return store.clarifications(workflowId);
    }

    public List<EtoTask> tasks(String workflowId) {
        return store.tasks(workflowId);
    }

    public List<EtoTestPlanItem> tests(String workflowId) {
        return store.tests(workflowId);
    }

    public List<EtoAcceptanceCriterion> acceptance(String workflowId) {
        return store.acceptance(workflowId);
    }

    public List<EtoResourceLease> resourceLeases(String workflowId) {
        return store.leases(workflowId);
    }

    public List<String> events(String workflowId) {
        return store.events(workflowId);
    }

    /** Starts workflow execution on the orchestrator worker. */
    public void startAsync(String workflowId) {
        if (!activeRuns.add(workflowId)) {
            return;
        }
        workers.submit(() -> {
            try {
                run(workflowId, Integer.getInteger("evo-code.eto.maxSteps", 200));
            } catch (RuntimeException e) {
                EvoCodeLog.error("eto", "ETO workflow " + workflowId + " run failed: "
                        + e.getMessage(), e);
                store.getWorkflow(workflowId).ifPresent(wf -> {
                    store.updateWorkflow(updated(wf, EtoState.FAILED, EtoStage.DELIVERY,
                            "FAILED", wf.report(), wf.businessAnalysis(), wf.technicalDesign(),
                            wf.discoveryJson(), wf.planJson(), wf.resourcePlanJson(),
                            wf.currentTaskId(), wf.blocker(), e.getMessage(), wf.cycle()));
                });
            } finally {
                activeRuns.remove(workflowId);
            }
        });
    }

    /** Runs up to maxSteps engine steps synchronously. */
    public EtoWorkflow run(String workflowId, int maxSteps) {
        EtoWorkflow wf = require(workflowId);
        int steps = Math.max(1, maxSteps);
        for (int i = 0; i < steps; i++) {
            wf = runStep(workflowId);
            EtoState s = wf.stateEnum();
            if (s.isTerminal() || s == EtoState.WAITING_FOR_USER
                    || s == EtoState.WAITING_FOR_RESOURCES || s == EtoState.PAUSED
                    || s == EtoState.BLOCKED) {
                break;
            }
        }
        return require(workflowId);
    }

    public EtoWorkflow runStep(String workflowId) {
        ReentrantLock lock = locks.computeIfAbsent(workflowId, k -> new ReentrantLock());
        lock.lock();
        try {
            return runStepInternal(workflowId);
        } finally {
            lock.unlock();
        }
    }

    /** Answers a clarification/assumption question and resumes when no blocking question remains. */
    public EtoWorkflow answerClarification(String workflowId, String clarificationId,
                                           String answer) {
        EtoWorkflow wf = require(workflowId);
        EtoClarification answered = store.answerClarification(clarificationId, answer);
        if (answered == null) {
            throw new IllegalArgumentException("Unknown clarification: " + clarificationId);
        }
        publish(workflowId, EvoCodeEventType.ETO_CLARIFICATION_ANSWERED,
                "{\"clarificationId\":\"" + clarificationId + "\"}");
        // Resource-fallback answers adjust the planned resource hints.
        String lower = answer == null ? "" : answer.toLowerCase(Locale.ROOT);
        if (lower.contains("cpu") || lower.contains("fallback") || lower.contains("alternative")) {
            ObjectNode meta = meta(wf);
            if (meta.has("resourceHints") && meta.get("resourceHints").isArray()) {
                ArrayNode kept = mapper.createArrayNode();
                for (JsonNode n : meta.get("resourceHints")) {
                    String v = n.asText("").toLowerCase(Locale.ROOT);
                    if (!v.contains("gpu") && !v.contains("vram")) kept.add(n.asText());
                }
                meta.set("resourceHints", kept);
                store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                        wf.completionStatus(), wf.report(), wf.businessAnalysis(),
                        wf.technicalDesign(), wf.discoveryJson(), meta.toString(),
                        wf.resourcePlanJson(), wf.currentTaskId(), wf.blocker(), wf.lastError(),
                        wf.cycle()));
            }
        }
        List<EtoClarification> all = store.clarifications(workflowId);
        boolean blockingOpen = all.stream().anyMatch(c -> c.blocking()
                && EtoClarification.KIND_QUESTION.equals(c.kind())
                && EtoClarification.OPEN.equals(c.status()));
        if (!blockingOpen) {
            for (EtoRequirement r : store.requirements(workflowId)) {
                if (!"RESOLVED".equals(r.clarificationStatus())) {
                    store.updateRequirement(r.withClarificationStatus("RESOLVED"));
                }
            }
            EtoWorkflow current = require(workflowId);
            if (current.stateEnum() == EtoState.WAITING_FOR_USER) {
                EtoState next = EtoState.DISCOVERY;
                EtoWorkflow changed = transition(workflowId, next, EtoStage.DISCOVERY,
                        "clarification answered; resuming workflow");
                publish(workflowId, EvoCodeEventType.ETO_CLARIFICATION_REQUIRED,
                        "{\"status\":\"answered\"}");
                return changed;
            }
            if (current.stateEnum() == EtoState.WAITING_FOR_RESOURCES) {
                EtoWorkflow changed = transition(workflowId, EtoState.RESOURCE_PLANNING,
                        EtoStage.RESOURCE_PLANNING, "resource alternative answered; retrying");
                return changed;
            }
        }
        return require(workflowId);
    }

    public EtoWorkflow resume(String workflowId) {
        EtoWorkflow wf = require(workflowId);
        switch (wf.stateEnum()) {
            case WAITING_FOR_USER -> {
                List<EtoClarification> all = store.clarifications(workflowId);
                boolean blockingOpen = all.stream().anyMatch(c -> c.blocking()
                        && EtoClarification.KIND_QUESTION.equals(c.kind())
                        && EtoClarification.OPEN.equals(c.status()));
                if (blockingOpen) return wf;
                return transition(workflowId, EtoState.DISCOVERY, EtoStage.DISCOVERY,
                        "clarification resolved; resuming");
            }
            case WAITING_FOR_RESOURCES -> {
                return transition(workflowId, EtoState.RESOURCE_PLANNING,
                        EtoStage.RESOURCE_PLANNING, "resuming resource planning");
            }
            case PAUSED, BLOCKED -> {
                EtoState target = stateForStage(wf.stageEnum());
                return transition(workflowId, target, wf.stageEnum(), "resumed by user");
            }
            default -> {
                return wf;
            }
        }
    }

    public EtoWorkflow resumeAndRun(String workflowId) {
        resume(workflowId);
        return run(workflowId, Integer.getInteger("evo-code.eto.maxSteps", 200));
    }

    public EtoWorkflow pause(String workflowId) {
        EtoWorkflow wf = require(workflowId);
        if (wf.stateEnum().isTerminal() || wf.stateEnum() == EtoState.PAUSED) return wf;
        resources.releaseTaskLeases(workflowId, null);
        return transition(workflowId, EtoState.PAUSED, wf.stageEnum(), "paused by user");
    }

    public EtoWorkflow cancel(String workflowId) {
        EtoWorkflow wf = require(workflowId);
        if (wf.stateEnum().isTerminal()) return wf;
        for (EtoTask t : store.tasks(workflowId)) {
            if (!"COMPLETED".equals(t.status())) {
                store.updateTask(t.withStatus("CANCELLED", "workflow cancelled", t.evidence()));
            }
        }
        resources.releaseTaskLeases(workflowId, null);
        return transition(workflowId, EtoState.CANCELLED, EtoStage.DELIVERY,
                "cancelled by user");
    }

    public int recoverExpiredLeases() {
        return resources.recoverExpiredLeases();
    }

    /** Resumes workflows paused by restart recovery (explicit, bounded to safe tasks). */
    public int resumeInterruptedWorkflows() {
        int count = 0;
        for (EtoWorkflow wf : store.listWorkflows()) {
            if (wf.stateEnum() == EtoState.PAUSED
                    && wf.lastError() != null
                    && wf.lastError().toLowerCase(Locale.ROOT).contains("interrupted at restart")) {
                try {
                    resume(wf.id());
                    startAsync(wf.id());
                    count++;
                } catch (RuntimeException e) {
                    EvoCodeLog.warn("eto", "Could not resume ETO workflow " + wf.id() + ": "
                            + e.getMessage());
                }
            }
        }
        return count;
    }

    // ------------------------------------------------------------ state machine steps

    private EtoWorkflow runStepInternal(String workflowId) {
        EtoWorkflow wf = require(workflowId);
        EtoState state = wf.stateEnum();
        if (state.isTerminal() || state == EtoState.WAITING_FOR_USER
                || state == EtoState.WAITING_FOR_RESOURCES || state == EtoState.PAUSED
                || state == EtoState.BLOCKED) {
            return wf;
        }
        return switch (state) {
            case RECEIVED, REQUIREMENTS_ANALYSIS, CLARIFICATION_REQUIRED -> stepRequirements(wf);
            case DISCOVERY -> stepDiscovery(wf);
            case RESOURCE_PLANNING -> stepResourcePlanning(wf);
            case BUSINESS_ANALYSIS -> stepBusiness(wf);
            case TECHNICAL_DESIGN -> stepTechnicalDesign(wf);
            case IMPLEMENTATION_PLANNING -> stepImplementationPlanning(wf);
            case TEST_PLANNING -> stepTestPlanning(wf);
            case READY_FOR_IMPLEMENTATION -> transition(workflowId, EtoState.IMPLEMENTING,
                    EtoStage.IMPLEMENTATION, "planning complete; starting implementation");
            case IMPLEMENTING -> stepImplementing(wf);
            case VERIFYING -> stepVerifying(wf);
            case RECOVERY -> stepRecovery(wf);
            case ACCEPTANCE -> stepAcceptance(wf);
            default -> wf;
        };
    }

    private EtoWorkflow stepRequirements(EtoWorkflow wf) {
        if (wf.stateEnum() == EtoState.RECEIVED) {
            wf = transition(wf.id(), EtoState.REQUIREMENTS_ANALYSIS, EtoStage.REQUIREMENTS,
                    "starting requirements analysis");
        }
        if ((wf.discoveryJson() == null || wf.discoveryJson().isBlank()
                || "{}".equals(wf.discoveryJson().trim()))
                && wf.workspaceId() != null && !wf.workspaceId().isBlank()) {
            try {
                String pre = discoveryEngine.discover(wf.id(), wf.workspaceId(), wf.assignment());
                if (pre != null && !pre.isBlank() && !"{}".equals(pre.trim())) {
                    wf = store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                            wf.completionStatus(), wf.report(), wf.businessAnalysis(),
                            wf.technicalDesign(), pre, wf.planJson(), wf.resourcePlanJson(),
                            wf.currentTaskId(), wf.blocker(), wf.lastError(), wf.cycle()));
                }
            } catch (RuntimeException ignored) {
                // discovery is best-effort before clarification; stepDiscovery will retry
            }
        }
        List<EtoRequirement> existing = store.requirements(wf.id());
        if (existing.isEmpty()) {
            EtoRequirementsEngine.Result result = requirementsEngine.analyze(wf.id(),
                    wf.assignment(), wf.workspaceId());
            for (EtoRequirement r : result.requirements()) {
                store.addRequirement(r);
            }
            for (EtoClarification c : result.clarifications()) {
                store.addClarification(c);
            }
            ObjectNode meta = meta(wf);
            ArrayNode criteria = mapper.createArrayNode();
            result.acceptanceCriteria().forEach(criteria::add);
            meta.set("acceptanceCriteria", criteria);
            ArrayNode hints = mapper.createArrayNode();
            result.resourceHints().forEach(hints::add);
            meta.set("resourceHints", hints);
            meta.put("explicitAcceptance", result.explicitAcceptanceCriteria());
            ObjectNode assumptions = meta.putObject("assumptions");
            for (int i = 0; i < result.assumptions().size(); i++) {
                assumptions.put("a" + i, result.assumptions().get(i));
            }
            wf = store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                    wf.completionStatus(), wf.report(), wf.businessAnalysis(),
                    wf.technicalDesign(), wf.discoveryJson(), meta.toString(),
                    wf.resourcePlanJson(), wf.currentTaskId(), wf.blocker(), wf.lastError(),
                    wf.cycle()));
            event(wf.id(), EvoCodeEventType.ETO_CLARIFICATION_REQUIRED,
                    "{\"requirements\":" + result.requirements().size()
                            + ",\"blockingQuestions\":" + result.blockingQuestions().size() + "}");
        }
        List<EtoClarification> all = store.clarifications(wf.id());
        List<EtoClarification> open = all.stream().filter(c -> c.blocking()
                && EtoClarification.KIND_QUESTION.equals(c.kind())
                && EtoClarification.OPEN.equals(c.status())).toList();
        if (!open.isEmpty()) {
            EtoWorkflow cur = require(wf.id());
            if (cur.stateEnum() == EtoState.REQUIREMENTS_ANALYSIS) {
                cur = transition(wf.id(), EtoState.CLARIFICATION_REQUIRED, EtoStage.CLARIFICATION,
                        "blocking ambiguity requires user clarification");
            }
            if (cur.stateEnum() == EtoState.CLARIFICATION_REQUIRED) {
                EtoWorkflow waiting = transition(wf.id(), EtoState.WAITING_FOR_USER,
                        EtoStage.CLARIFICATION, open.get(0).question());
                waiting = store.updateWorkflow(updated(waiting, waiting.stateEnum(),
                        waiting.stageEnum(), waiting.completionStatus(), waiting.report(),
                        waiting.businessAnalysis(), waiting.technicalDesign(),
                        waiting.discoveryJson(), waiting.planJson(), waiting.resourcePlanJson(),
                        waiting.currentTaskId(), open.get(0).question(), waiting.lastError(),
                        waiting.cycle()));
                publish(wf.id(), EvoCodeEventType.ETO_CLARIFICATION_REQUIRED,
                        "{\"blockingQuestions\":" + open.size() + "}");
                return waiting;
            }
            return cur;
        }
        for (EtoRequirement r : store.requirements(wf.id())) {
            if (!"RESOLVED".equals(r.clarificationStatus())) {
                store.updateRequirement(r.withClarificationStatus("RESOLVED"));
            }
        }
        EtoWorkflow cur = require(wf.id());
        if (cur.stateEnum() == EtoState.REQUIREMENTS_ANALYSIS
                || cur.stateEnum() == EtoState.CLARIFICATION_REQUIRED
                || cur.stateEnum() == EtoState.WAITING_FOR_USER) {
            return transition(wf.id(), EtoState.DISCOVERY, EtoStage.DISCOVERY,
                    "requirements complete; beginning discovery");
        }
        return cur;
    }

    private EtoWorkflow stepDiscovery(EtoWorkflow wf) {
        if (wf.discoveryJson() == null || wf.discoveryJson().isBlank()
                || "{}".equals(wf.discoveryJson().trim())) {
            String discoveryJson = discoveryEngine.discover(wf.id(), wf.workspaceId(),
                    wf.assignment());
            wf = store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                    wf.completionStatus(), wf.report(), wf.businessAnalysis(),
                    wf.technicalDesign(), discoveryJson, wf.planJson(), wf.resourcePlanJson(),
                    wf.currentTaskId(), wf.blocker(), wf.lastError(), wf.cycle()));
        }
        return transition(wf.id(), EtoState.RESOURCE_PLANNING, EtoStage.RESOURCE_PLANNING,
                "discovery completed; planning resources");
    }

    private EtoWorkflow stepResourcePlanning(EtoWorkflow wf) {
        ObjectNode meta = meta(wf);
        List<String> hints = stringList(meta.path("resourceHints"));
        ObjectNode resourcePlan = mapper.createObjectNode();
        EtoResourceManager.Snapshot snapshot = null;
        if (!hints.isEmpty() && resources != null) {
            EtoTask planningTask = new EtoTask("workflow-planning", wf.id(), null,
                    "Workflow resource planning", "Validate planned resources", "BUILD",
                    List.of(), List.of(), "", List.of(), "", List.of(), List.of(), hints,
                    "LOW", "LOW", "Resource capacity check", "", "", List.of(), "PENDING",
                    0, "", "", null, null, Instant.now(), Instant.now());
            EtoResourceManager.AllocationResult allocation =
                    resources.allocate(wf, planningTask, hints);
            resourcePlan.put("granted", allocation.granted());
            resourcePlan.put("hints", mapper.valueToTree(hints));
            if (!allocation.granted()) {
                resourcePlan.put("error", allocation.error());
                wf = store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                        wf.completionStatus(), wf.report(), wf.businessAnalysis(),
                        wf.technicalDesign(), wf.discoveryJson(), meta.toString(),
                        resourcePlan.toString(), wf.currentTaskId(), allocation.error(),
                        allocation.error(), wf.cycle()));
                EtoWorkflow waiting = transition(wf.id(), EtoState.WAITING_FOR_RESOURCES,
                        EtoStage.RESOURCE_PLANNING, allocation.error());
                waiting = store.updateWorkflow(updated(waiting, waiting.stateEnum(),
                        waiting.stageEnum(), waiting.completionStatus(), waiting.report(),
                        waiting.businessAnalysis(), waiting.technicalDesign(),
                        waiting.discoveryJson(), waiting.planJson(), waiting.resourcePlanJson(),
                        waiting.currentTaskId(), allocation.error(), allocation.error(),
                        waiting.cycle()));
                addResourceQuestion(waiting.id(), allocation.error());
                publish(waiting.id(), EvoCodeEventType.ETO_FAILURE,
                        "{\"type\":\"RESOURCE_SHORTAGE\",\"error\":\""
                                + escape(allocation.error()) + "\"}");
                return waiting;
            }
            resources.releaseTaskLeases(wf.id(), "workflow-planning");
            event(wf.id(), EvoCodeEventType.ETO_RESOURCE_ALLOCATED,
                    "{\"task\":\"workflow-planning\",\"hints\":" + mapper.valueToTree(hints) + "}");
        }
        resourcePlan.put("checkedAt", Instant.now().toString());
        resourcePlan.put("snapshot", resources.discoverJson());
        wf = store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                wf.completionStatus(), wf.report(), wf.businessAnalysis(), wf.technicalDesign(),
                wf.discoveryJson(), wf.planJson(), resourcePlan.toString(), wf.currentTaskId(),
                wf.blocker(), wf.lastError(), wf.cycle()));
        return transition(wf.id(), EtoState.BUSINESS_ANALYSIS, EtoStage.BUSINESS_ANALYSIS,
                "resource plan established");
    }

    private EtoWorkflow stepBusiness(EtoWorkflow wf) {
        List<EtoRequirement> reqs = store.requirements(wf.id());
        List<String> assumptions = assumptionList(meta(wf));
        String business = planner.businessAnalysis(wf, reqs, assumptions, wf.discoveryJson());
        wf = store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                wf.completionStatus(), wf.report(), business, wf.technicalDesign(),
                wf.discoveryJson(), wf.planJson(), wf.resourcePlanJson(), wf.currentTaskId(),
                wf.blocker(), wf.lastError(), wf.cycle()));
        return transition(wf.id(), EtoState.TECHNICAL_DESIGN, EtoStage.TECHNICAL_DESIGN,
                "business analysis complete");
    }

    private EtoWorkflow stepTechnicalDesign(EtoWorkflow wf) {
        List<EtoRequirement> reqs = store.requirements(wf.id());
        String design = planner.technicalDesign(wf, reqs, wf.discoveryJson());
        wf = store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                wf.completionStatus(), wf.report(), wf.businessAnalysis(), design,
                wf.discoveryJson(), wf.planJson(), wf.resourcePlanJson(), wf.currentTaskId(),
                wf.blocker(), wf.lastError(), wf.cycle()));
        return transition(wf.id(), EtoState.IMPLEMENTATION_PLANNING,
                EtoStage.IMPLEMENTATION_PLANNING, "technical design complete");
    }

    private EtoWorkflow stepImplementationPlanning(EtoWorkflow wf) {
        if (store.tasks(wf.id()).isEmpty()) {
            List<EtoRequirement> reqs = store.requirements(wf.id());
            ObjectNode meta = meta(wf);
            List<String> criteria = stringList(meta.path("acceptanceCriteria"));
            List<String> hints = stringList(meta.path("resourceHints"));
            EtoPlanner.PlanResult plan = planner.plan(wf, reqs, criteria, wf.discoveryJson(),
                    hints);
            if (planner.hasDependencyCycle(plan.tasks())) {
                EtoWorkflow blocked = transition(wf.id(), EtoState.BLOCKED,
                        EtoStage.IMPLEMENTATION_PLANNING, "dependency cycle in implementation plan");
                blocked = store.updateWorkflow(updated(blocked, blocked.stateEnum(),
                        blocked.stageEnum(), "BLOCKED", blocked.report(),
                        blocked.businessAnalysis(), blocked.technicalDesign(),
                        blocked.discoveryJson(), blocked.planJson(), blocked.resourcePlanJson(),
                        blocked.currentTaskId(), "dependency cycle in implementation plan",
                        "dependency cycle detected", blocked.cycle()));
                return blocked;
            }
            store.replaceTasks(wf.id(), plan.tasks());
            store.replaceTests(wf.id(), plan.tests());
            store.replaceAcceptance(wf.id(), plan.acceptance());
            // Requirement traceability to tasks/tests.
            for (EtoRequirement req : reqs) {
                List<String> taskIds = plan.tasks().stream()
                        .filter(t -> t.requirementIds().contains(req.id()))
                        .map(EtoTask::id).toList();
                List<String> testIds = plan.tests().stream()
                        .filter(t -> req.id().equals(t.requirementId()))
                        .map(EtoTestPlanItem::id).toList();
                String trace = "tasks=" + taskIds + "; tests=" + testIds;
                store.updateRequirement(req.withTraceability(trace));
            }
            meta.put("planRevision", Math.max(1, meta.path("planRevision").asInt(0) + 1));
            meta.put("planReason", "INITIAL");
            ArrayNode planTasks = mapper.createArrayNode();
            for (EtoTask t : plan.tasks()) {
                ObjectNode tn = planTasks.addObject();
                tn.put("id", t.id());
                tn.put("title", t.title());
                tn.put("status", t.status());
                tn.set("dependencies", mapper.valueToTree(t.dependencies()));
                tn.set("requirementIds", mapper.valueToTree(t.requirementIds()));
                tn.put("acceptanceCriteria", t.acceptanceCriteria());
            }
            meta.set("planTasks", planTasks);
            String planJson = meta.toString();
            wf = store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                    wf.completionStatus(), wf.report(), wf.businessAnalysis(),
                    wf.technicalDesign(), wf.discoveryJson(), planJson,
                    wf.resourcePlanJson(), wf.currentTaskId(), wf.blocker(), wf.lastError(),
                    wf.cycle()));
            recordPlanRevision(wf, "INITIAL", List.of(),
                    plan.tasks().stream().map(EtoTask::id).toList(), planJson);
            event(wf.id(), EvoCodeEventType.ETO_STAGE_TRANSITION,
                    "{\"stage\":\"IMPLEMENTATION_PLANNING\",\"tasks\":" + plan.tasks().size()
                            + "}");
        }
        return transition(wf.id(), EtoState.TEST_PLANNING, EtoStage.TEST_PLANNING,
                "implementation plan generated");
    }

    private EtoWorkflow stepTestPlanning(EtoWorkflow wf) {
        List<EtoRequirement> reqs = store.requirements(wf.id());
        List<EtoTestPlanItem> tests = store.tests(wf.id());
        // Ensure every mandatory requirement has at least one verification method.
        boolean added = false;
        List<EtoTestPlanItem> mutable = new ArrayList<>(tests);
        Set<String> covered = new HashSet<>();
        for (EtoTestPlanItem t : tests) {
            if (t.requirementId() != null && !t.requirementId().isBlank()) {
                covered.add(t.requirementId());
            }
        }
        int idx = tests.size() + 1;
        for (EtoRequirement req : reqs) {
            if (EtoRequirementClass.MANDATORY.name().equals(req.classification())
                    && !covered.contains(req.id())) {
                String taskId = store.tasks(wf.id()).stream()
                        .filter(t -> t.requirementIds().contains(req.id()))
                        .map(EtoTask::id).findFirst().orElse("");
                mutable.add(new EtoTestPlanItem(String.format(Locale.ROOT, "ETO-TEST-%03d",
                        idx++), wf.id(), req.id(), taskId, "VERIFICATION",
                        "Verify " + req.id() + ": " + req.acceptanceCriterion(), "",
                        "exit code 0 and evidence for " + req.id(), "NOT_EXECUTED", "", 0,
                        Instant.now(), Instant.now()));
                added = true;
            }
        }
        if (added) {
            store.replaceTests(wf.id(), mutable);
        }
        if (store.acceptance(wf.id()).isEmpty()) {
            EtoPlanner.PlanResult plan = planner.plan(wf, reqs,
                    stringList(meta(wf).path("acceptanceCriteria")), wf.discoveryJson(),
                    stringList(meta(wf).path("resourceHints")));
            store.replaceAcceptance(wf.id(), plan.acceptance());
        }
        event(wf.id(), EvoCodeEventType.ETO_STAGE_TRANSITION,
                "{\"stage\":\"TEST_PLANNING\",\"tests\":" + mutable.size() + "}");
        return transition(wf.id(), EtoState.READY_FOR_IMPLEMENTATION,
                EtoStage.TEST_PLANNING, "test plan complete");
    }

    private EtoWorkflow stepImplementing(EtoWorkflow wf) {
        List<EtoTask> allTasks = store.tasks(wf.id());
        if (allTasks.isEmpty()) {
            return failWorkflow(wf, "No implementation tasks exist");
        }
        List<EtoTask> eligible = new ArrayList<>();
        for (EtoTask t : allTasks) {
            if (!"PENDING".equals(t.status())) continue;
            boolean depsOk = true;
            for (String dep : t.dependencies()) {
                EtoTask d = allTasks.stream().filter(x -> x.id().equals(dep)).findFirst()
                        .orElse(null);
                if (d == null || !"COMPLETED".equals(d.status())) {
                    depsOk = false;
                    break;
                }
            }
            if (depsOk) eligible.add(t);
        }
        if (eligible.isEmpty()) {
            return transition(wf.id(), EtoState.VERIFYING, EtoStage.VERIFICATION,
                    "no eligible pending implementation tasks");
        }
        List<EtoTask> batch = new ArrayList<>();
        batch.add(eligible.get(0));
        for (int i = 1; i < eligible.size(); i++) {
            EtoTask candidate = eligible.get(i);
            boolean safe = true;
            for (EtoTask chosen : batch) {
                if (!canRunInParallel(chosen, candidate)) { safe = false; break; }
            }
            if (safe) batch.add(candidate);
        }
        if (batch.size() > 1) {
            return executeParallelBatch(wf, batch, allTasks);
        }
        EtoTask next = batch.get(0);
        EtoTask running = next.withAttemptStarted();
        store.updateTask(running);
        EtoWorkflow current = store.updateWorkflow(updated(wf, wf.stateEnum(), wf.stageEnum(),
                wf.completionStatus(), wf.report(), wf.businessAnalysis(), wf.technicalDesign(),
                wf.discoveryJson(), wf.planJson(), wf.resourcePlanJson(), running.id(),
                wf.blocker(), wf.lastError(), wf.cycle()));
        publish(wf.id(), EvoCodeEventType.ETO_TASK_STARTED,
                "{\"taskId\":\"" + running.id() + "\",\"attempt\":" + running.attempts() + "}");
        EtoResourceManager.AllocationResult allocation = resources.allocate(current, running,
                running.requiredResources());
        if (!allocation.granted()) {
            store.updateTask(next.withStatus("PENDING", "RESOURCE_SHORTAGE: "
                    + allocation.error(), next.evidence()));
            addResourceQuestion(wf.id(), allocation.error());
            EtoWorkflow waiting = transition(wf.id(), EtoState.WAITING_FOR_RESOURCES,
                    EtoStage.RESOURCE_PLANNING, allocation.error());
            waiting = store.updateWorkflow(updated(waiting, waiting.stateEnum(),
                    waiting.stageEnum(), waiting.completionStatus(), waiting.report(),
                    waiting.businessAnalysis(), waiting.technicalDesign(),
                    waiting.discoveryJson(), waiting.planJson(), waiting.resourcePlanJson(),
                    waiting.currentTaskId(), allocation.error(), allocation.error(),
                    waiting.cycle()));
            publish(wf.id(), EvoCodeEventType.ETO_FAILURE,
                    "{\"type\":\"RESOURCE_SHORTAGE\",\"taskId\":\"" + running.id()
                            + "\",\"error\":\"" + escape(allocation.error()) + "\"}");
            return waiting;
        }
        for (EtoResourceLease lease : allocation.leases()) {
            publish(wf.id(), EvoCodeEventType.ETO_RESOURCE_ALLOCATED,
                    "{\"leaseId\":\"" + lease.id() + "\",\"taskId\":\""
                            + running.id() + "\",\"type\":\"" + lease.resourceType() + "\"}");
        }
        EtoTaskExecutor.ExecutionResult result;
        try {
            result = taskExecutor.execute(current, running, allTasks);
        } catch (RuntimeException e) {
            result = EtoTaskExecutor.ExecutionResult.failed(e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage());
        }
        resources.releaseTaskLeases(wf.id(), running.id());
        if (result.sessionId() != null && !result.sessionId().isBlank()
                && !result.sessionId().equals(current.sessionId())) {
            // The workflow references the most recent real task session (tasks are
            // individually isolated; see SessionEtoTaskExecutor).
            current = store.updateWorkflow(updated(current, current.stateEnum(),
                    current.stageEnum(), current.completionStatus(), current.report(),
                    current.businessAnalysis(), current.technicalDesign(),
                    current.discoveryJson(), current.planJson(), current.resourcePlanJson(),
                    current.currentTaskId(), current.blocker(), current.lastError(),
                    current.cycle(), result.sessionId()));
        }
        if (result.success()) {
            EtoTask done = running.withStatus("COMPLETED", "", result.evidence());
            store.updateTask(done);
            publish(wf.id(), EvoCodeEventType.ETO_TASK_COMPLETED,
                    "{\"taskId\":\"" + done.id() + "\",\"state\":\"COMPLETED\"}");
            EtoWorkflow refreshed = require(wf.id());
            boolean allDone = store.tasks(wf.id()).stream()
                    .allMatch(t -> "COMPLETED".equals(t.status()));
            if (allDone) {
                return transition(wf.id(), EtoState.VERIFYING, EtoStage.VERIFICATION,
                        "all implementation tasks completed");
            }
            return refreshed;
        }
        String error = result.error() == null || result.error().isBlank()
                ? "task execution failed" : result.error();
        EtoTask failed = running.withStatus("FAILED", error, result.evidence());
        store.updateTask(failed);
        publish(wf.id(), EvoCodeEventType.ETO_FAILURE,
                "{\"taskId\":\"" + running.id() + "\",\"error\":\"" + escape(error) + "\"}");
        EtoRecoveryPolicy.Decision decision = recoveryPolicy.classify(error, running);
        publish(wf.id(), EvoCodeEventType.ETO_RECOVERY,
                "{\"taskId\":\"" + running.id() + "\",\"type\":\""
                        + decision.type() + "\",\"retryable\":" + decision.retryable() + "}");
        if (!decision.retryable()) {
            EtoWorkflow cur = require(wf.id());
            String report = reportBuilder.build(cur, "FAILED", store.requirements(wf.id()),
                    store.clarifications(wf.id()), store.tasks(wf.id()), store.tests(wf.id()),
                    store.acceptance(wf.id()), store.leases(wf.id()), store.events(wf.id()));
            EtoWorkflow failedWf = transition(wf.id(), EtoState.RECOVERY, EtoStage.ITERATION,
                    error);
            failedWf = store.updateWorkflow(updated(failedWf, failedWf.stateEnum(),
                    failedWf.stageEnum(), "FAILED", report, failedWf.businessAnalysis(),
                    failedWf.technicalDesign(), failedWf.discoveryJson(), failedWf.planJson(),
                    failedWf.resourcePlanJson(), failedWf.currentTaskId(), failedWf.blocker(),
                    error, failedWf.cycle()));
            resources.releaseTaskLeases(wf.id(), null);
            return transition(wf.id(), EtoState.FAILED, EtoStage.DELIVERY, error);
        }
        EtoWorkflow repairResult = createRepairTask(require(wf.id()), running, error,
                "implementation task failure");
        if (repairResult != null) return repairResult;
        return transition(wf.id(), EtoState.RECOVERY, EtoStage.ITERATION, error);
    }

    /** Whether two eligible tasks may safely run concurrently (disjoint file/module ownership). */
    public boolean canRunInParallel(EtoTask a, EtoTask b) {
        if (a.dependencies().contains(b.id()) || b.dependencies().contains(a.id())) return false;
        if (!a.affectedRepository().equals(b.affectedRepository())
                && !a.affectedRepository().isBlank() && !b.affectedRepository().isBlank()) {
            return true;
        }
        if (a.affectedModules().isEmpty() || b.affectedModules().isEmpty()) return false;
        for (String m : a.affectedModules()) {
            if (b.affectedModules().contains(m)) return false;
        }
        return true;
    }

    private EtoWorkflow executeParallelBatch(EtoWorkflow wf, List<EtoTask> batch,
                                             List<EtoTask> allTasks) {
        List<EtoTask> runningTasks = new ArrayList<>();
        List<EtoResourceLease> batchLeases = new ArrayList<>();
        for (EtoTask t : batch) {
            EtoTask running = t.withAttemptStarted();
            store.updateTask(running);
            runningTasks.add(running);
            publish(wf.id(), EvoCodeEventType.ETO_TASK_STARTED,
                    "{\"taskId\":\"" + running.id() + "\",\"attempt\":" + running.attempts() + "}");
            EtoResourceManager.AllocationResult alloc = resources.allocate(wf, running,
                    running.requiredResources());
            if (!alloc.granted()) {
                store.updateTask(t.withStatus("PENDING", "RESOURCE_SHORTAGE: "
                        + alloc.error(), t.evidence()));
                for (EtoTask marked : runningTasks) {
                    if (!marked.id().equals(running.id())) {
                        store.updateTask(marked.withStatus("PENDING", "batch resource shortage",
                                marked.evidence()));
                    }
                }
                resources.releaseTaskLeases(wf.id(), null);
                addResourceQuestion(wf.id(), alloc.error());
                EtoWorkflow waiting = transition(wf.id(), EtoState.WAITING_FOR_RESOURCES,
                        EtoStage.RESOURCE_PLANNING, alloc.error());
                return store.updateWorkflow(updated(waiting, waiting.stateEnum(),
                        waiting.stageEnum(), waiting.completionStatus(), waiting.report(),
                        waiting.businessAnalysis(), waiting.technicalDesign(),
                        waiting.discoveryJson(), waiting.planJson(), waiting.resourcePlanJson(),
                        waiting.currentTaskId(), alloc.error(), alloc.error(),
                        waiting.cycle()));
            }
            batchLeases.addAll(alloc.leases());
        }
        for (EtoResourceLease lease : batchLeases) {
            publish(wf.id(), EvoCodeEventType.ETO_RESOURCE_ALLOCATED,
                    "{\"leaseId\":\"" + lease.id() + "\",\"taskId\":\""
                            + lease.taskId() + "\",\"type\":\"" + lease.resourceType() + "\"}");
        }
        List<java.util.concurrent.CompletableFuture<EtoTaskExecutor.ExecutionResult>> futures =
                new ArrayList<>();
        for (EtoTask running : runningTasks) {
            futures.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return taskExecutor.execute(wf, running, allTasks);
                } catch (RuntimeException e) {
                    return EtoTaskExecutor.ExecutionResult.failed(e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage());
                }
            }, parallelPool));
        }
        List<EtoTaskExecutor.ExecutionResult> results = new ArrayList<>();
        for (var f : futures) {
            try { results.add(f.join()); }
            catch (RuntimeException e) {
                results.add(EtoTaskExecutor.ExecutionResult.failed(e.getMessage()));
            }
        }
        // Keep the workflow pointing at a real task session (each parallel task has
        // its own isolated session).
        String batchSessionId = results.stream().map(EtoTaskExecutor.ExecutionResult::sessionId)
                .filter(id -> id != null && !id.isBlank()).findFirst().orElse("");
        if (!batchSessionId.isBlank() && !batchSessionId.equals(wf.sessionId())) {
            EtoWorkflow currentWf = require(wf.id());
            store.updateWorkflow(updated(currentWf, currentWf.stateEnum(),
                    currentWf.stageEnum(), currentWf.completionStatus(), currentWf.report(),
                    currentWf.businessAnalysis(), currentWf.technicalDesign(),
                    currentWf.discoveryJson(), currentWf.planJson(),
                    currentWf.resourcePlanJson(), currentWf.currentTaskId(),
                    currentWf.blocker(), currentWf.lastError(), currentWf.cycle(),
                    batchSessionId));
        }
        EtoTask failedTask = null;
        String firstError = "";
        for (int i = 0; i < runningTasks.size(); i++) {
            EtoTask running = runningTasks.get(i);
            EtoTaskExecutor.ExecutionResult result = results.get(i);
            resources.releaseTaskLeases(wf.id(), running.id());
            if (result.success()) {
                EtoTask done = running.withStatus("COMPLETED", "", result.evidence());
                store.updateTask(done);
                publish(wf.id(), EvoCodeEventType.ETO_TASK_COMPLETED,
                        "{\"taskId\":\"" + done.id() + "\",\"state\":\"COMPLETED\"}");
            } else {
                String error = result.error() == null || result.error().isBlank()
                        ? "task execution failed" : result.error();
                EtoTask failed = running.withStatus("FAILED", error, result.evidence());
                store.updateTask(failed);
                publish(wf.id(), EvoCodeEventType.ETO_FAILURE,
                        "{\"taskId\":\"" + running.id() + "\",\"error\":\""
                                + escape(error) + "\"}");
                if (failedTask == null) { failedTask = failed; firstError = error; }
            }
        }
        if (failedTask != null) {
            EtoRecoveryPolicy.Decision decision = recoveryPolicy.classify(firstError, failedTask);
            publish(wf.id(), EvoCodeEventType.ETO_RECOVERY,
                    "{\"taskId\":\"" + failedTask.id() + "\",\"type\":\""
                            + decision.type() + "\",\"retryable\":" + decision.retryable() + "}");
            if (decision.retryable()) {
                EtoWorkflow repaired = createRepairTask(require(wf.id()), failedTask,
                        firstError, "parallel implementation task failure");
                if (repaired != null) return repaired;
            }
            return transition(wf.id(), EtoState.RECOVERY, EtoStage.ITERATION, firstError);
        }
        EtoWorkflow refreshed = require(wf.id());
        boolean allDone = store.tasks(wf.id()).stream()
                .allMatch(t -> "COMPLETED".equals(t.status()));
        if (allDone) {
            return transition(wf.id(), EtoState.VERIFYING, EtoStage.VERIFICATION,
                    "parallel implementation tasks completed");
        }
        return refreshed;
    }

    private EtoWorkflow stepVerifying(EtoWorkflow wf) {
        List<EtoTestPlanItem> tests = store.tests(wf.id());
        EtoTestPlanItem next = tests.stream().filter(t -> "NOT_EXECUTED".equals(t.status()))
                .findFirst().orElse(null);
        if (next == null) {
            return transition(wf.id(), EtoState.ACCEPTANCE, EtoStage.ACCEPTANCE,
                    "all verification items executed");
        }
        EtoTask task = store.tasks(wf.id()).stream()
                .filter(t -> t.id().equals(next.taskId())).findFirst().orElse(null);
        if (task == null && next.requirementId() != null && !next.requirementId().isBlank()) {
            task = store.tasks(wf.id()).stream()
                    .filter(t -> t.requirementIds().contains(next.requirementId()))
                    .findFirst().orElse(null);
        }
        String workspaceRoot = workspaceRoot(wf);
        EtoVerificationRunner.VerificationResult result = verificationRunner.run(wf, task,
                next, workspaceRoot);
        EtoTestPlanItem updated = next.withResult(result.status(), result.evidence());
        store.updateTest(updated);
        publish(wf.id(), EvoCodeEventType.ETO_VERIFICATION_RESULT,
                "{\"testId\":\"" + next.id() + "\",\"status\":\"" + result.status()
                        + "\",\"passed\":" + result.passed() + "}");
        if (!result.passed()) {
            publish(wf.id(), EvoCodeEventType.ETO_FAILURE,
                    "{\"testId\":\"" + next.id() + "\",\"error\":\""
                            + escape(result.evidence()) + "\"}");
            EtoTask failedTask = new EtoTask("VERIFY-" + next.id(), wf.id(), null,
                    "Verification " + next.id(), next.description(), "TESTER", List.of(),
                    next.requirementId().isBlank() ? List.of() : List.of(next.requirementId()),
                    "", List.of(), "", List.of(), List.of(), List.of(), "LOW", "LOW",
                    "Run verification", next.expected(), next.expected(), List.of(),
                    "FAILED", 1, result.evidence(), result.evidence(), null, null,
                    Instant.now(), Instant.now());
            EtoWorkflow repaired = createRepairTask(require(wf.id()), failedTask,
                    result.evidence(), "verification failure");
            if (repaired != null) {
                // re-open the failed test for re-verification after repair
                store.updateTest(new EtoTestPlanItem(next.id(), next.workflowId(),
                        next.requirementId(), next.taskId(), next.testType(), next.description(),
                        next.command(), next.expected(), "NOT_EXECUTED",
                        result.evidence(), updated.attempts(), next.createdAt(), Instant.now()));
                return repaired;
            }
            return transition(wf.id(), EtoState.ACCEPTANCE, EtoStage.ACCEPTANCE,
                    "verification failed and repair budget exhausted");
        }
        EtoWorkflow refreshed = require(wf.id());
        boolean allExecuted = store.tests(wf.id()).stream()
                .allMatch(t -> !"NOT_EXECUTED".equals(t.status()));
        if (allExecuted) {
            return transition(wf.id(), EtoState.ACCEPTANCE, EtoStage.ACCEPTANCE,
                    "verification complete");
        }
        return refreshed;
    }

    private EtoWorkflow stepRecovery(EtoWorkflow wf) {
        List<EtoTask> tasks = store.tasks(wf.id());
        boolean pending = tasks.stream().anyMatch(t -> "PENDING".equals(t.status()));
        if (pending) {
            return transition(wf.id(), EtoState.IMPLEMENTING, EtoStage.IMPLEMENTATION,
                    "recovery complete; resuming implementation");
        }
        boolean testsPending = store.tests(wf.id()).stream()
                .anyMatch(t -> "NOT_EXECUTED".equals(t.status()));
        if (testsPending) {
            return transition(wf.id(), EtoState.VERIFYING, EtoStage.VERIFICATION,
                    "recovery complete; resuming verification");
        }
        return transition(wf.id(), EtoState.ACCEPTANCE, EtoStage.ACCEPTANCE,
                "recovery complete; evaluating acceptance");
    }

    private EtoWorkflow stepAcceptance(EtoWorkflow wf) {
        List<EtoRequirement> reqs = store.requirements(wf.id());
        List<EtoTask> tasks = store.tasks(wf.id());
        List<EtoTestPlanItem> tests = store.tests(wf.id());
        List<EtoAcceptanceCriterion> criteria = store.acceptance(wf.id());
        Set<String> completedReqs = new LinkedHashSet<>();
        for (EtoTask t : tasks) {
            if ("COMPLETED".equals(t.status())) {
                completedReqs.addAll(t.requirementIds());
            }
        }
        Set<String> passedTestReqs = new LinkedHashSet<>();
        for (EtoTestPlanItem t : tests) {
            if ("PASSED".equals(t.status()) && t.requirementId() != null
                    && !t.requirementId().isBlank()) {
                passedTestReqs.add(t.requirementId());
            }
        }
        List<EtoRequirement> mandatory = reqs.stream()
                .filter(r -> EtoRequirementClass.MANDATORY.name().equals(r.classification()))
                .toList();
        List<String> outstanding = new ArrayList<>();
        for (EtoRequirement req : mandatory) {
            boolean impl = completedReqs.contains(req.id());
            boolean test = passedTestReqs.contains(req.id());
            if (!impl) outstanding.add(req.id() + " has no completed implementation task");
            if (!test) outstanding.add(req.id() + " has no passed verification test");
        }
        boolean allMandatoryReqPassed = outstanding.isEmpty();
        List<EtoAcceptanceCriterion> updatedCriteria = new ArrayList<>();
        for (EtoAcceptanceCriterion c : criteria) {
            boolean passed;
            if (c.requirementId() != null && !c.requirementId().isBlank()) {
                passed = completedReqs.contains(c.requirementId())
                        && passedTestReqs.contains(c.requirementId())
                        && allMandatoryReqPassed;
            } else {
                passed = allMandatoryReqPassed;
            }
            String evidence = "completedTasksReqs=" + completedReqs
                    + "; passedTestsReqs=" + passedTestReqs
                    + (passed ? "" : "; outstanding=" + outstanding);
            EtoAcceptanceCriterion result = c.withResult(
                    passed ? EtoAcceptanceCriterion.PASSED : EtoAcceptanceCriterion.FAILED,
                    evidence);
            store.updateAcceptance(result);
            updatedCriteria.add(result);
            if (c.mandatory() && !passed) {
                outstanding.add("acceptance criterion " + c.id() + " not satisfied: "
                        + c.criterion());
            }
        }
        boolean criteriaPassed = updatedCriteria.stream()
                .allMatch(c -> !c.mandatory() || EtoAcceptanceCriterion.PASSED.equals(c.status()));
        boolean allPassed = allMandatoryReqPassed && criteriaPassed && !mandatory.isEmpty()
                && tasks.stream().anyMatch(t -> "COMPLETED".equals(t.status()));
        if (allPassed) {
            EtoWorkflow cur = require(wf.id());
            String report = reportBuilder.build(cur, "COMPLETED", reqs,
                    store.clarifications(wf.id()), tasks, tests, updatedCriteria,
                    store.leases(wf.id()), store.events(wf.id()));
            resources.releaseTaskLeases(wf.id(), null);
            EtoWorkflow accepted = store.updateWorkflow(updated(cur, EtoState.ACCEPTANCE,
                    EtoStage.ACCEPTANCE, "COMPLETED", report, cur.businessAnalysis(),
                    cur.technicalDesign(), cur.discoveryJson(), cur.planJson(),
                    cur.resourcePlanJson(), "", "", "", cur.cycle()));
            publish(wf.id(), EvoCodeEventType.ETO_ACCEPTANCE, "{\"status\":\"PASSED\"}");
            EtoWorkflow completed = transition(wf.id(), EtoState.COMPLETED, EtoStage.DELIVERY,
                    "all mandatory acceptance criteria satisfied");
            publish(wf.id(), EvoCodeEventType.ETO_DELIVERY,
                    "{\"status\":\"COMPLETED\",\"reportBytes\":" + report.length() + "}");
            return completed;
        }
        EtoWorkflow cur = require(wf.id());
        String completion = tasks.stream().anyMatch(t -> "COMPLETED".equals(t.status()))
                || tests.stream().anyMatch(t -> "PASSED".equals(t.status()))
                ? "PARTIALLY_COMPLETED" : "BLOCKED";
        String blocker = String.join("; ", outstanding);
        String report = reportBuilder.build(cur, completion, reqs,
                store.clarifications(wf.id()), tasks, tests, updatedCriteria,
                store.leases(wf.id()), store.events(wf.id()));
        resources.releaseTaskLeases(wf.id(), null);
        cur = store.updateWorkflow(updated(cur, EtoState.ACCEPTANCE, EtoStage.ACCEPTANCE,
                completion, report, cur.businessAnalysis(), cur.technicalDesign(),
                cur.discoveryJson(), cur.planJson(), cur.resourcePlanJson(), "",
                blocker, blocker, cur.cycle()));
        publish(wf.id(), EvoCodeEventType.ETO_ACCEPTANCE,
                "{\"status\":\"FAILED\",\"completion\":\"" + completion + "\"}");
        EtoWorkflow blocked = transition(wf.id(), EtoState.BLOCKED, EtoStage.DELIVERY,
                blocker.isBlank() ? "mandatory acceptance criteria not satisfied" : blocker);
        return store.updateWorkflow(updated(blocked, blocked.stateEnum(), blocked.stageEnum(),
                completion, report, blocked.businessAnalysis(), blocked.technicalDesign(),
                blocked.discoveryJson(), blocked.planJson(), blocked.resourcePlanJson(), "",
                blocker, blocker, blocked.cycle()));
    }

    // ------------------------------------------------------------ helpers

    private EtoWorkflow createRepairTask(EtoWorkflow wf, EtoTask failedTask, String error,
                                         String context) {
        ObjectNode meta = meta(wf);
        int repairs = meta.path("repairCount").asInt(0);
        if (repairs >= maxRepairs) {
            return null;
        }
        EtoRecoveryPolicy.Decision decision = recoveryPolicy.classify(error, failedTask);
        if (!decision.retryable()) {
            return null;
        }
        repairs++;
        meta.put("repairCount", repairs);
        String id = String.format(Locale.ROOT, "ETO-REPAIR-%03d", repairs);
        List<String> deps = failedTask.dependencies();
        List<String> reqIds = failedTask.requirementIds();
        EtoTask repair = new EtoTask(id, wf.id(), failedTask.id(),
                "Repair failure from " + failedTask.id(),
                "Root cause (" + decision.type() + "): " + error
                        + " | Diagnose and repair the failed " + context + ".",
                "BUILD", deps, reqIds, failedTask.affectedRepository(),
                failedTask.affectedModules(), "Repair the failure and restore verification.",
                failedTask.requiredTools(), failedTask.requiredSkills(),
                failedTask.requiredResources(), "MEDIUM", "MEDIUM",
                "Investigate failure evidence, apply minimal correct repair, re-verify.",
                failedTask.verificationProcedure(), failedTask.acceptanceCriteria(),
                failedTask.deliverables(), "PENDING", 0, "", "", null, null,
                Instant.now(), Instant.now());
        List<EtoTask> tasks = new ArrayList<>();
        for (EtoTask existingTask : store.tasks(wf.id())) {
            if (existingTask.dependencies().contains(failedTask.id())) {
                List<String> replaced = new ArrayList<>(existingTask.dependencies());
                replaced.replaceAll(d -> d.equals(failedTask.id()) ? id : d);
                tasks.add(new EtoTask(existingTask.id(), existingTask.workflowId(),
                        existingTask.parentTaskId(), existingTask.title(),
                        existingTask.description(), existingTask.role(), replaced,
                        existingTask.requirementIds(), existingTask.affectedRepository(),
                        existingTask.affectedModules(), existingTask.expectedChanges(),
                        existingTask.requiredTools(), existingTask.requiredSkills(),
                        existingTask.requiredResources(), existingTask.complexity(),
                        existingTask.risk(), existingTask.implementationStrategy(),
                        existingTask.verificationProcedure(),
                        existingTask.acceptanceCriteria(), existingTask.deliverables(),
                        existingTask.status(), existingTask.attempts(),
                        existingTask.evidence(), existingTask.error(),
                        existingTask.startedAt(), existingTask.completedAt(),
                        existingTask.createdAt(), Instant.now()));
            } else {
                tasks.add(existingTask);
            }
        }
        tasks.add(repair);
        store.replaceTasks(wf.id(), tasks);
        // Re-open tests associated with the failed task/requirement for the repair task.
        List<EtoTestPlanItem> tests = new ArrayList<>();
        for (EtoTestPlanItem t : store.tests(wf.id())) {
            if (failedTask.id().startsWith("VERIFY-") && t.id().equals(
                    failedTask.id().substring("VERIFY-".length()))
                    || t.taskId().equals(failedTask.id())) {
                tests.add(new EtoTestPlanItem(t.id(), t.workflowId(), t.requirementId(),
                        id, t.testType(), t.description(), t.command(), t.expected(),
                        "NOT_EXECUTED", t.evidence(), t.attempts(), t.createdAt(),
                        Instant.now()));
            } else {
                tests.add(t);
            }
        }
        store.replaceTests(wf.id(), tests);
        meta.put("planRevision", Math.max(1, meta.path("planRevision").asInt(0) + 1));
        meta.put("planReason", "REPAIR_TASK");
        meta.put("lastRepairTaskId", id);
        String revisionPlanJson = meta.toString();
        EtoWorkflow cur = store.updateWorkflow(updated(wf, wf.stateEnum(), EtoStage.ITERATION,
                wf.completionStatus(), wf.report(), wf.businessAnalysis(), wf.technicalDesign(),
                wf.discoveryJson(), revisionPlanJson, wf.resourcePlanJson(), id,
                wf.blocker(), error, wf.cycle() + 1));
        List<String> preserved = store.tasks(wf.id()).stream()
                .filter(t -> "COMPLETED".equals(t.status()))
                .map(EtoTask::id).toList();
        recordPlanRevision(cur, "REPAIR_TASK", preserved,
                store.tasks(wf.id()).stream().map(EtoTask::id).toList(), revisionPlanJson);
        publish(wf.id(), EvoCodeEventType.ETO_RECOVERY,
                "{\"repairTask\":\"" + id + "\",\"failedTask\":\"" + failedTask.id()
                        + "\",\"classification\":\"" + decision.type() + "\"}");
        return transition(wf.id(), EtoState.RECOVERY, EtoStage.ITERATION,
                "repair task created: " + id);
    }

    private void recordPlanRevision(EtoWorkflow wf, String reason,
                                    List<String> preservedTaskIds, List<String> taskIds,
                                    String planJson) {
        AdaptiveIntelligenceService intelligence = intelligenceSupplier.get();
        if (intelligence == null || wf == null) {
            return;
        }
        try {
            int revision = 1;
            ObjectNode meta = meta(wf);
            revision = Math.max(1, meta.path("planRevision").asInt(1));
            intelligence.savePlanRevision(new PlanRevision(UUID.randomUUID().toString(),
                    wf.id(), wf.id(), revision, reason, preservedTaskIds, taskIds,
                    planJson == null ? "{}" : planJson, System.currentTimeMillis()));
        } catch (RuntimeException e) {
            EvoCodeLog.warn("eto", "Plan revision persistence failed: " + e.getMessage());
        }
    }

    private EtoWorkflow failWorkflow(EtoWorkflow wf, String error) {
        EtoWorkflow cur = require(wf.id());
        String report = reportBuilder.build(cur, "FAILED", store.requirements(wf.id()),
                store.clarifications(wf.id()), store.tasks(wf.id()), store.tests(wf.id()),
                store.acceptance(wf.id()), store.leases(wf.id()), store.events(wf.id()));
        resources.releaseTaskLeases(wf.id(), null);
        cur = store.updateWorkflow(updated(cur, cur.stateEnum(), cur.stageEnum(), "FAILED",
                report, cur.businessAnalysis(), cur.technicalDesign(), cur.discoveryJson(),
                cur.planJson(), cur.resourcePlanJson(), cur.currentTaskId(), cur.blocker(),
                error, cur.cycle()));
        return transition(wf.id(), EtoState.FAILED, EtoStage.DELIVERY, error);
    }

    private void addResourceQuestion(String workflowId, String error) {
        List<EtoClarification> existing = store.clarifications(workflowId);
        boolean already = existing.stream().anyMatch(c -> c.blocking()
                && EtoClarification.KIND_QUESTION.equals(c.kind())
                && c.question().contains("Resource shortage"));
        if (already) return;
        store.addClarification(new EtoClarification(UUID.randomUUID().toString(), workflowId,
                EtoClarification.KIND_QUESTION, true,
                "Resource shortage: " + error + ". Provide the required resource or approve a "
                        + "CPU/alternative fallback strategy?",
                "ETO will not silently grant GPU or scarce resources when unavailable.",
                "", EtoClarification.OPEN, Instant.now(), null));
        publish(workflowId, EvoCodeEventType.ETO_CLARIFICATION_REQUIRED,
                "{\"reason\":\"RESOURCE_SHORTAGE\"}");
    }

    private EtoWorkflow transition(String workflowId, EtoState next, EtoStage stage,
                                   String reason) {
        EtoWorkflow current = require(workflowId);
        if (current.stateEnum() == next) {
            if (stage != null && current.stageEnum() != stage) {
                return store.updateWorkflow(updated(current, next, stage,
                        current.completionStatus(), current.report(),
                        current.businessAnalysis(), current.technicalDesign(),
                        current.discoveryJson(), current.planJson(), current.resourcePlanJson(),
                        current.currentTaskId(), current.blocker(), reason, current.cycle()));
            }
            return current;
        }
        EtoWorkflow updated = store.transitionWorkflow(workflowId, next, stage, reason);
        publish(workflowId, EvoCodeEventType.ETO_STAGE_TRANSITION,
                "{\"state\":\"" + next + "\",\"stage\":\""
                        + (stage == null ? updated.stage() : stage) + "\",\"reason\":\""
                        + escape(reason) + "\"}");
        return updated;
    }

    private EtoWorkflow updated(EtoWorkflow w, EtoState state, EtoStage stage,
                                String completionStatus, String report, String business,
                                String technical, String discovery, String planJson,
                                String resourcePlanJson, String currentTaskId,
                                String blocker, String lastError, int cycle) {
        return updated(w, state, stage, completionStatus, report, business, technical,
                discovery, planJson, resourcePlanJson, currentTaskId, blocker, lastError,
                cycle, w.sessionId());
    }

    private EtoWorkflow updated(EtoWorkflow w, EtoState state, EtoStage stage,
                                String completionStatus, String report, String business,
                                String technical, String discovery, String planJson,
                                String resourcePlanJson, String currentTaskId,
                                String blocker, String lastError, int cycle,
                                String sessionId) {
        return new EtoWorkflow(w.id(), w.title(), w.assignment(), w.workspaceId(),
                sessionId == null ? w.sessionId() : sessionId, w.providerId(), w.modelId(),
                state.name(), stage.name(), cycle, completionStatus == null ? ""
                : completionStatus, report == null ? "" : report,
                business == null ? "" : business, technical == null ? "" : technical,
                discovery == null ? "{}" : discovery,
                planJson == null ? "{}" : planJson,
                resourcePlanJson == null ? "{}" : resourcePlanJson,
                currentTaskId == null ? "" : currentTaskId,
                blocker == null ? "" : blocker, lastError == null ? "" : lastError,
                w.createdAt(), Instant.now());
    }

    private ObjectNode meta(EtoWorkflow w) {
        try {
            JsonNode node = mapper.readTree(w.planJson() == null || w.planJson().isBlank()
                    ? "{}" : w.planJson());
            return node.isObject() ? (ObjectNode) node : mapper.createObjectNode();
        } catch (Exception e) {
            return mapper.createObjectNode();
        }
    }

    private static List<String> stringList(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> { if (!n.asText("").isBlank()) list.add(n.asText()); });
        }
        return list;
    }

    private static List<String> assumptionList(ObjectNode meta) {
        List<String> list = new ArrayList<>();
        JsonNode a = meta.path("assumptions");
        if (a.isObject()) {
            a.fields().forEachRemaining(e -> { if (!e.getValue().asText("").isBlank())
                list.add(e.getValue().asText()); });
        }
        return list;
    }

    private static EtoState stateForStage(EtoStage stage) {
        return switch (stage) {
            case REQUIREMENTS -> EtoState.REQUIREMENTS_ANALYSIS;
            case CLARIFICATION -> EtoState.CLARIFICATION_REQUIRED;
            case DISCOVERY -> EtoState.DISCOVERY;
            case RESOURCE_PLANNING -> EtoState.RESOURCE_PLANNING;
            case BUSINESS_ANALYSIS -> EtoState.BUSINESS_ANALYSIS;
            case TECHNICAL_DESIGN -> EtoState.TECHNICAL_DESIGN;
            case IMPLEMENTATION_PLANNING -> EtoState.IMPLEMENTATION_PLANNING;
            case TEST_PLANNING -> EtoState.TEST_PLANNING;
            case IMPLEMENTATION -> EtoState.IMPLEMENTING;
            case VERIFICATION -> EtoState.VERIFYING;
            case ITERATION -> EtoState.RECOVERY;
            case ACCEPTANCE, DELIVERY -> EtoState.ACCEPTANCE;
        };
    }

    private String workspaceRoot(EtoWorkflow wf) {
        WorkspaceService ws = workspaceSupplier.get();
        if (ws != null && wf.workspaceId() != null && !wf.workspaceId().isBlank()) {
            Workspace workspace = ws.getWorkspace(wf.workspaceId()).orElse(null);
            if (workspace != null && workspace.rootPath() != null) {
                return workspace.rootPath();
            }
        }
        return "";
    }

    private EtoWorkflow require(String workflowId) {
        return store.getWorkflow(workflowId).orElseThrow(() ->
                new IllegalArgumentException("Unknown ETO workflow: " + workflowId));
    }

    private void publish(String workflowId, EvoCodeEventType type, String dataJson) {
        store.appendEvent(workflowId, type.name(), dataJson);
        event(workflowId, type, dataJson);
    }

    private void event(String workflowId, EvoCodeEventType type, String dataJson) {
        if (eventBus == null) return;
        try {
            String sessionId = store.getWorkflow(workflowId)
                    .map(EtoWorkflow::sessionId).orElse(null);
            eventBus.publish(StandardEvent.of(type, sessionId == null || sessionId.isBlank()
                    ? null : sessionId, dataJson));
        } catch (RuntimeException ignored) {
        }
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n");
    }

    private static String shorten(String text, int max) {
        return text == null ? "" : text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
