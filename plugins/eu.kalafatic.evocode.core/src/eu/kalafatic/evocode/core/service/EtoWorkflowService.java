package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.eto.EtoAcceptanceCriterion;
import eu.kalafatic.evocode.core.eto.EtoClarification;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.eto.EtoResourceLease;
import eu.kalafatic.evocode.core.eto.EtoStage;
import eu.kalafatic.evocode.core.eto.EtoState;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;

import java.util.List;
import java.util.Optional;

/** Durable persistence contract for Engineering Task Orchestration (ETO). */
public interface EtoWorkflowService {

    EtoWorkflow createWorkflow(EtoWorkflow workflow);

    EtoWorkflow updateWorkflow(EtoWorkflow workflow);

    Optional<EtoWorkflow> getWorkflow(String workflowId);

    List<EtoWorkflow> listWorkflows();

    /** Validates and persists a workflow state transition and appends a transition event. */
    EtoWorkflow transitionWorkflow(String workflowId, EtoState nextState, EtoStage nextStage,
                                   String reason);

    EtoRequirement addRequirement(EtoRequirement requirement);

    EtoRequirement updateRequirement(EtoRequirement requirement);

    List<EtoRequirement> requirements(String workflowId);

    EtoClarification addClarification(EtoClarification clarification);

    EtoClarification answerClarification(String clarificationId, String answer);

    List<EtoClarification> clarifications(String workflowId);

    void replaceTasks(String workflowId, List<EtoTask> tasks);

    EtoTask updateTask(EtoTask task);

    List<EtoTask> tasks(String workflowId);

    void replaceTests(String workflowId, List<EtoTestPlanItem> tests);

    EtoTestPlanItem updateTest(EtoTestPlanItem test);

    List<EtoTestPlanItem> tests(String workflowId);

    EtoResourceLease recordLease(EtoResourceLease lease);

    EtoResourceLease updateLease(EtoResourceLease lease);

    List<EtoResourceLease> leases(String workflowId);

    List<EtoResourceLease> activeLeases();

    List<EtoResourceLease> allLeases();

    void replaceAcceptance(String workflowId, List<EtoAcceptanceCriterion> criteria);

    EtoAcceptanceCriterion updateAcceptance(EtoAcceptanceCriterion criterion);

    List<EtoAcceptanceCriterion> acceptance(String workflowId);

    void appendEvent(String workflowId, String type, String dataJson);

    List<String> events(String workflowId);
}
