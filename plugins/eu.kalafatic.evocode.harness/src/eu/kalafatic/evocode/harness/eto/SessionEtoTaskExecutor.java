package eu.kalafatic.evocode.harness.eto;

import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.core.model.Message;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Default ETO task executor: submits each task to the existing SessionExecutor and waits
 * for the existing agent runtime to reach a terminal state. It does not execute model or
 * tool logic itself.
 */
public final class SessionEtoTaskExecutor implements EtoTaskExecutor {

    private final Supplier<SessionService> sessions;
    private final Supplier<SessionExecutor> executor;
    private final long timeoutSeconds;

    public SessionEtoTaskExecutor(Supplier<SessionService> sessions,
                                  Supplier<SessionExecutor> executor, long timeoutSeconds) {
        this.sessions = sessions;
        this.executor = executor;
        this.timeoutSeconds = timeoutSeconds <= 0 ? 600 : timeoutSeconds;
    }

    @Override
    public ExecutionResult execute(EtoWorkflow workflow, EtoTask task, List<EtoTask> plan) {
        SessionService sessionService = sessions.get();
        SessionExecutor sessionExecutor = executor.get();
        if (sessionService == null || sessionExecutor == null) {
            return ExecutionResult.failed("Session runtime is unavailable for ETO task execution");
        }
        String sessionId = "";
        try {
            // Deterministic session-isolation rule: every ETO task execution gets its
            // own dedicated session. A workflow session is never reused across tasks or
            // parallel siblings, so conversation history cannot leak from one bounded
            // task into another and concurrent tasks never collide on one session.
            if (workflow.workspaceId() == null || workflow.workspaceId().isBlank()) {
                return ExecutionResult.failed("ETO task requires a workspace");
            }
            Map<String, String> metadata = new java.util.LinkedHashMap<>();
            metadata.put("etoWorkflowId", workflow.id());
            metadata.put("etoTaskId", task.id());
            metadata.put("etoSessionScope", "task-isolated");
            String pressure = workflowPressure(workflow);
            if (!pressure.isBlank()) {
                metadata.put("evolution.pressure", pressure);
            }
            Session session = sessionService.createSession(new SessionService.CreateSessionRequest(
                    "ETO " + workflow.title() + " [" + task.id() + "]", workflow.workspaceId(),
                    blankToNull(workflow.providerId()), blankToNull(workflow.modelId()),
                    null, Map.copyOf(metadata)));
            sessionId = session.getId();
            String prompt = buildPrompt(workflow, task, plan);
            sessionExecutor.submit(sessionId, prompt, blankToNull(workflow.providerId()),
                    blankToNull(workflow.modelId()));
            long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
            SessionState state = sessionService.getSession(sessionId)
                    .map(Session::getState).orElse(SessionState.FAILED);
            while (System.currentTimeMillis() < deadline) {
                Session latest = sessionService.getSession(sessionId).orElse(null);
                if (latest != null) {
                    state = latest.getState();
                    if (state == SessionState.COMPLETED
                            || state == SessionState.WAITING_FOR_APPROVAL
                            || state == SessionState.FAILED
                            || state == SessionState.CANCELLED
                            || state == SessionState.ARCHIVED) {
                        break;
                    }
                }
                try { Thread.sleep(150L); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return new ExecutionResult(false, "", "ETO task wait interrupted", sessionId);
                }
            }
            String evidence = lastAssistantEvidence(sessionService, sessionId);
            if (state == SessionState.COMPLETED) {
                return ExecutionResult.ok("Session " + sessionId + " COMPLETED. " + evidence,
                        sessionId);
            }
            if (state == SessionState.WAITING_FOR_APPROVAL) {
                return ExecutionResult.ok("Session " + sessionId
                        + " WAITING_FOR_APPROVAL (implementation produced changes pending "
                        + "review approval). " + evidence, sessionId);
            }
            if (state == SessionState.FAILED || state == SessionState.CANCELLED) {
                return new ExecutionResult(false, evidence,
                        "Session " + sessionId + " ended in " + state + ". " + evidence,
                        sessionId);
            }
            return new ExecutionResult(false, evidence,
                    "ETO task timed out after " + timeoutSeconds + "s in state " + state,
                    sessionId);
        } catch (RuntimeException e) {
            return new ExecutionResult(false, "",
                    "ETO task submission failed: " + (e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()), sessionId);
        }
    }

    private String buildPrompt(EtoWorkflow workflow, EtoTask task, List<EtoTask> plan) {
        StringBuilder out = new StringBuilder();
        out.append("ETO ENGINEERING TASK ").append(task.id()).append("\n\n");
        out.append("Workflow: ").append(workflow.title()).append("\n");
        out.append("Overall assignment:\n").append(workflow.assignment()).append("\n\n");
        out.append("Task title: ").append(task.title()).append("\n");
        out.append("Task description: ").append(task.description()).append("\n");
        out.append("Implementation strategy: ").append(task.implementationStrategy()).append("\n");
        out.append("Affected repository: ").append(task.affectedRepository()).append("\n");
        out.append("Affected modules: ").append(task.affectedModules()).append("\n");
        out.append("Requirement IDs: ").append(task.requirementIds()).append("\n");
        out.append("Acceptance criteria: ").append(task.acceptanceCriteria()).append("\n");
        out.append("Verification procedure: ").append(task.verificationProcedure()).append("\n");
        out.append("Deliverables: ").append(task.deliverables()).append("\n");
        out.append("Expected changes: ").append(task.expectedChanges()).append("\n");
        out.append("\nComplete ONLY this bounded task. Preserve existing APIs and user changes. "
                + "Do not perform git state-changing operations. Inspect the relevant file(s) "
                + "once, then make the required change with edit_file or write_file (do not "
                + "re-read the same file repeatedly). Run the build/tests and report exact "
                + "changed files, commands run, and actual test results.\n");
        return out.toString();
    }

    private String workflowPressure(EtoWorkflow workflow) {
        try {
            com.fasterxml.jackson.databind.JsonNode meta = new com.fasterxml.jackson.databind
                    .ObjectMapper().readTree(workflow.planJson() == null
                    || workflow.planJson().isBlank() ? "{}" : workflow.planJson());
            if (meta.has("evolutionPressure")) {
                return String.valueOf(Math.max(0, Math.min(100,
                        meta.path("evolutionPressure").asInt(0))));
            }
        } catch (Exception ignored) {
            // absent/invalid metadata means default pressure 0
        }
        return "";
    }

    private String lastAssistantEvidence(SessionService service, String sessionId) {
        try {
            List<Message> messages = service.listMessages(sessionId);
            for (int i = messages.size() - 1; i >= 0; i--) {
                Message m = messages.get(i);
                if (m.role() == eu.kalafatic.evocode.core.model.MessageRole.ASSISTANT
                        && m.content() != null && !m.content().isBlank()) {
                    String content = m.content().replaceAll("\\s+", " ").trim();
                    return content.length() > 1200 ? content.substring(0, 1200) + "…" : content;
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
