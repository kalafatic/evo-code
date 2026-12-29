package eu.kalafatic.evocode.persistence.recovery;

import eu.kalafatic.evocode.core.eto.EtoResourceLease;
import eu.kalafatic.evocode.core.eto.EtoStage;
import eu.kalafatic.evocode.core.eto.EtoState;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.service.EtoWorkflowService;

import java.time.Instant;

/**
 * Restart recovery for ETO workflows: interrupted active workflows are paused with a
 * durable reason, RUNNING tasks are returned to PENDING, and orphaned resource leases
 * are released so a later resume can reacquire resources safely.
 */
public final class EtoRecoveryService {

    private final EtoWorkflowService workflows;

    public EtoRecoveryService(EtoWorkflowService workflows) {
        this.workflows = workflows;
    }

    public int recover() {
        int recovered = 0;
        for (EtoWorkflow wf : workflows.listWorkflows()) {
            EtoState state = wf.stateEnum();
            if (state.isTerminal() || state == EtoState.RECEIVED
                    || state == EtoState.WAITING_FOR_USER
                    || state == EtoState.WAITING_FOR_RESOURCES
                    || state == EtoState.PAUSED || state == EtoState.BLOCKED) {
                continue;
            }
            try {
                EtoWorkflow paused = wf.withState(EtoState.PAUSED, wf.stageEnum(),
                        "interrupted at restart; workflow paused and resumable");
                workflows.updateWorkflow(paused);
                workflows.appendEvent(wf.id(), "WORKFLOW_RECOVERED",
                        "{\"from\":\"" + wf.state() + "\",\"to\":\"PAUSED\","
                                + "\"reason\":\"process restart\"}");
                recovered++;
            } catch (RuntimeException e) {
                EvoCodeLog.warn("recovery", "Could not pause interrupted ETO workflow "
                        + wf.id() + ": " + e.getMessage());
            }
        }
        for (EtoWorkflow wf : workflows.listWorkflows()) {
            for (EtoTask task : workflows.tasks(wf.id())) {
                if ("RUNNING".equals(task.status())) {
                    EtoTask reset = new EtoTask(task.id(), task.workflowId(),
                            task.parentTaskId(), task.title(), task.description(), task.role(),
                            task.dependencies(), task.requirementIds(),
                            task.affectedRepository(), task.affectedModules(),
                            task.expectedChanges(), task.requiredTools(),
                            task.requiredSkills(), task.requiredResources(),
                            task.complexity(), task.risk(), task.implementationStrategy(),
                            task.verificationProcedure(), task.acceptanceCriteria(),
                            task.deliverables(), "PENDING", task.attempts(),
                            task.evidence() + " interrupted at restart", "", null, null,
                            task.createdAt(), Instant.now());
                    workflows.updateTask(reset);
                    workflows.appendEvent(wf.id(), "TASK_INTERRUPTED",
                            "{\"taskId\":\"" + task.id() + "\"}");
                }
            }
            for (EtoTestPlanItem test : workflows.tests(wf.id())) {
                if ("RUNNING".equals(test.status())) {
                    workflows.updateTest(test.withResult("NOT_EXECUTED",
                            "interrupted at restart"));
                }
            }
        }
        for (EtoResourceLease lease : workflows.activeLeases()) {
            EtoResourceLease released = new EtoResourceLease(lease.id(), lease.workflowId(),
                    lease.taskId(), lease.resourceType(), lease.requested(), lease.granted(),
                    lease.unit(), EtoResourceLease.RELEASED, lease.leaseExpiresAt(),
                    lease.createdAt(), Instant.now(), "released at restart recovery");
            workflows.updateLease(released);
            workflows.appendEvent(lease.workflowId(), "RESOURCE_RELEASED",
                    "{\"leaseId\":\"" + lease.id() + "\",\"reason\":\"restart recovery\"}");
        }
        EvoCodeLog.info("recovery", "ETO recovery complete (" + recovered
                + " workflow(s) paused, stale leases released)");
        return recovered;
    }
}
