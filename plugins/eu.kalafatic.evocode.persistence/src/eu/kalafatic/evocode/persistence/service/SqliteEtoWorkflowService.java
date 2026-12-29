package eu.kalafatic.evocode.persistence.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.core.eto.EtoAcceptanceCriterion;
import eu.kalafatic.evocode.core.eto.EtoClarification;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.eto.EtoResourceLease;
import eu.kalafatic.evocode.core.eto.EtoStage;
import eu.kalafatic.evocode.core.eto.EtoState;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.core.service.EtoWorkflowService;
import eu.kalafatic.evocode.core.service.InvalidStateTransitionException;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** SQLite-backed durable ETO workflow/requirement/task/test/resource/acceptance store. */
public final class SqliteEtoWorkflowService implements EtoWorkflowService {

    private final SqliteDatabaseManager database;
    private final ObjectMapper mapper = new ObjectMapper();

    public SqliteEtoWorkflowService(SqliteDatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override
    public EtoWorkflow createWorkflow(EtoWorkflow workflow) {
        EtoWorkflow w = workflow.id() == null || workflow.id().isBlank()
                ? new EtoWorkflow(UUID.randomUUID().toString(), workflow.title(),
                workflow.assignment(), workflow.workspaceId(), workflow.sessionId(),
                workflow.providerId(), workflow.modelId(), workflow.state(),
                workflow.stage(), workflow.cycle(), workflow.completionStatus(),
                workflow.report(), workflow.businessAnalysis(), workflow.technicalDesign(),
                workflow.discoveryJson(), workflow.planJson(), workflow.resourcePlanJson(),
                workflow.currentTaskId(), workflow.blocker(), workflow.lastError(),
                workflow.createdAt(), workflow.updatedAt())
                : workflow;
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO eto_workflows(id,title,assignment,workspace_id,session_id,"
                            + "provider_id,model_id,state,stage,cycle,completion_status,report,"
                            + "business_analysis,technical_design,discovery_json,plan_json,"
                            + "resource_plan_json,current_task_id,blocker,last_error,"
                            + "created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                bindWorkflow(s, w);
                s.executeUpdate();
            }
        });
        appendEvent(w.id(), "WORKFLOW_CREATED", "{\"state\":\"" + w.state() + "\"}");
        return w;
    }

    @Override
    public EtoWorkflow updateWorkflow(EtoWorkflow workflow) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE eto_workflows SET title=?,assignment=?,workspace_id=?,session_id=?,"
                            + "provider_id=?,model_id=?,state=?,stage=?,cycle=?,completion_status=?,"
                            + "report=?,business_analysis=?,technical_design=?,discovery_json=?,"
                            + "plan_json=?,resource_plan_json=?,current_task_id=?,blocker=?,"
                            + "last_error=?,updated_at=? WHERE id=?")) {
                s.setString(1, workflow.title());
                s.setString(2, workflow.assignment());
                s.setString(3, workflow.workspaceId());
                s.setString(4, workflow.sessionId());
                s.setString(5, workflow.providerId());
                s.setString(6, workflow.modelId());
                s.setString(7, workflow.state());
                s.setString(8, workflow.stage());
                s.setInt(9, workflow.cycle());
                s.setString(10, workflow.completionStatus());
                s.setString(11, workflow.report());
                s.setString(12, workflow.businessAnalysis());
                s.setString(13, workflow.technicalDesign());
                s.setString(14, workflow.discoveryJson());
                s.setString(15, workflow.planJson());
                s.setString(16, workflow.resourcePlanJson());
                s.setString(17, workflow.currentTaskId());
                s.setString(18, workflow.blocker());
                s.setString(19, workflow.lastError());
                s.setString(20, (workflow.updatedAt() == null ? Instant.now()
                        : workflow.updatedAt()).toString());
                s.setString(21, workflow.id());
                s.executeUpdate();
            }
        });
        return getWorkflow(workflow.id()).orElse(workflow);
    }

    @Override
    public Optional<EtoWorkflow> getWorkflow(String workflowId) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_workflows WHERE id = ?")) {
                s.setString(1, workflowId);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.of(mapWorkflow(rs))
                            : Optional.<EtoWorkflow>empty();
                }
            }
        });
    }

    @Override
    public List<EtoWorkflow> listWorkflows() {
        return database.query(connection -> {
            List<EtoWorkflow> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_workflows ORDER BY updated_at DESC")) {
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        list.add(mapWorkflow(rs));
                    }
                }
            }
            return list;
        });
    }

    @Override
    public EtoWorkflow transitionWorkflow(String workflowId, EtoState nextState,
                                          EtoStage nextStage, String reason) {
        EtoWorkflow current = getWorkflow(workflowId).orElseThrow(() ->
                new IllegalArgumentException("Unknown ETO workflow: " + workflowId));
        if (nextState == null) {
            throw new IllegalArgumentException("nextState is required");
        }
        if (!current.stateEnum().canTransitionTo(nextState)) {
            throw new InvalidStateTransitionException("Invalid ETO transition for "
                    + workflowId + ": " + current.state() + " -> " + nextState);
        }
        EtoWorkflow updated = current.withState(nextState,
                nextStage == null ? current.stageEnum() : nextStage, reason);
        updateWorkflow(updated);
        String data = "{\"from\":\"" + current.state() + "\",\"to\":\"" + nextState
                + "\",\"stage\":\"" + updated.stage() + "\",\"reason\":\""
                + escape(reason) + "\"}";
        appendEvent(workflowId, "STAGE_TRANSITION", data);
        return updated;
    }

    @Override
    public EtoRequirement addRequirement(EtoRequirement requirement) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO eto_requirements(id,workflow_id,description,classification,"
                            + "acceptance_criterion,clarification_status,traceability,"
                            + "created_at) VALUES (?,?,?,?,?,?,?,?)")) {
                s.setString(1, requirement.id());
                s.setString(2, requirement.workflowId());
                s.setString(3, requirement.description());
                s.setString(4, requirement.classification());
                s.setString(5, requirement.acceptanceCriterion());
                s.setString(6, requirement.clarificationStatus());
                s.setString(7, requirement.traceability());
                s.setString(8, requirement.createdAt().toString());
                s.executeUpdate();
            }
        });
        return requirement;
    }

    @Override
    public EtoRequirement updateRequirement(EtoRequirement requirement) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE eto_requirements SET description=?,classification=?,"
                            + "acceptance_criterion=?,clarification_status=?,traceability=?"
                            + " WHERE workflow_id=? AND id=?")) {
                s.setString(1, requirement.description());
                s.setString(2, requirement.classification());
                s.setString(3, requirement.acceptanceCriterion());
                s.setString(4, requirement.clarificationStatus());
                s.setString(5, requirement.traceability());
                s.setString(6, requirement.workflowId());
                s.setString(7, requirement.id());
                s.executeUpdate();
            }
        });
        return requirement;
    }

    @Override
    public List<EtoRequirement> requirements(String workflowId) {
        return database.query(connection -> {
            List<EtoRequirement> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_requirements WHERE workflow_id=? ORDER BY id ASC")) {
                s.setString(1, workflowId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        list.add(new EtoRequirement(rs.getString("id"),
                                rs.getString("workflow_id"), rs.getString("description"),
                                rs.getString("classification"),
                                rs.getString("acceptance_criterion"),
                                rs.getString("clarification_status"),
                                rs.getString("traceability"),
                                Instant.parse(rs.getString("created_at"))));
                    }
                }
            }
            return list;
        });
    }

    @Override
    public EtoClarification addClarification(EtoClarification clarification) {
        EtoClarification c = clarification.id() == null || clarification.id().isBlank()
                ? new EtoClarification(UUID.randomUUID().toString(),
                clarification.workflowId(), clarification.kind(), clarification.blocking(),
                clarification.question(), clarification.reason(), clarification.answer(),
                clarification.status(), clarification.createdAt(), clarification.answeredAt())
                : clarification;
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO eto_clarifications(id,workflow_id,kind,blocking,question,"
                            + "reason,answer,status,created_at,answered_at) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, c.id());
                s.setString(2, c.workflowId());
                s.setString(3, c.kind());
                s.setInt(4, c.blocking() ? 1 : 0);
                s.setString(5, c.question());
                s.setString(6, c.reason());
                s.setString(7, c.answer());
                s.setString(8, c.status());
                s.setString(9, c.createdAt().toString());
                s.setString(10, c.answeredAt() != null ? c.answeredAt().toString() : null);
                s.executeUpdate();
            }
        });
        return c;
    }

    @Override
    public EtoClarification answerClarification(String clarificationId, String answer) {
        database.inTransaction(connection -> {
            String now = Instant.now().toString();
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE eto_clarifications SET answer=?, status=?, answered_at=? WHERE id=?")) {
                s.setString(1, answer == null ? "" : answer);
                s.setString(2, EtoClarification.ANSWERED);
                s.setString(3, now);
                s.setString(4, clarificationId);
                s.executeUpdate();
            }
        });
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_clarifications WHERE id=?")) {
                s.setString(1, clarificationId);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? mapClarification(rs) : null;
                }
            }
        });
    }

    @Override
    public List<EtoClarification> clarifications(String workflowId) {
        return database.query(connection -> {
            List<EtoClarification> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_clarifications WHERE workflow_id=? ORDER BY created_at ASC")) {
                s.setString(1, workflowId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        list.add(mapClarification(rs));
                    }
                }
            }
            return list;
        });
    }

    @Override
    public void replaceTasks(String workflowId, List<EtoTask> tasks) {
        database.inTransaction(connection -> {
            try (PreparedStatement del = connection.prepareStatement(
                    "DELETE FROM eto_tasks WHERE workflow_id=?")) {
                del.setString(1, workflowId);
                del.executeUpdate();
            }
            for (EtoTask t : tasks) {
                insertTask(connection, t);
            }
        });
    }

    private void insertTask(java.sql.Connection connection, EtoTask t) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(
                "INSERT INTO eto_tasks(id,workflow_id,parent_task_id,title,description,role,"
                        + "dependencies_json,requirement_ids_json,affected_repository,"
                        + "affected_modules_json,expected_changes,required_tools_json,"
                        + "required_skills_json,required_resources_json,complexity,risk,"
                        + "implementation_strategy,verification_procedure,acceptance_criteria,"
                        + "deliverables_json,status,attempts,evidence,error,started_at,"
                        + "completed_at,created_at,updated_at)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            s.setString(1, t.id());
            s.setString(2, t.workflowId());
            s.setString(3, t.parentTaskId());
            s.setString(4, t.title());
            s.setString(5, t.description());
            s.setString(6, t.role());
            s.setString(7, json(t.dependencies()));
            s.setString(8, json(t.requirementIds()));
            s.setString(9, t.affectedRepository());
            s.setString(10, json(t.affectedModules()));
            s.setString(11, t.expectedChanges());
            s.setString(12, json(t.requiredTools()));
            s.setString(13, json(t.requiredSkills()));
            s.setString(14, json(t.requiredResources()));
            s.setString(15, t.complexity());
            s.setString(16, t.risk());
            s.setString(17, t.implementationStrategy());
            s.setString(18, t.verificationProcedure());
            s.setString(19, t.acceptanceCriteria());
            s.setString(20, json(t.deliverables()));
            s.setString(21, t.status());
            s.setInt(22, t.attempts());
            s.setString(23, t.evidence());
            s.setString(24, t.error());
            s.setString(25, t.startedAt() != null ? t.startedAt().toString() : null);
            s.setString(26, t.completedAt() != null ? t.completedAt().toString() : null);
            s.setString(27, t.createdAt().toString());
            s.setString(28, t.updatedAt().toString());
            s.executeUpdate();
        }
    }

    @Override
    public EtoTask updateTask(EtoTask task) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE eto_tasks SET status=?,attempts=?,evidence=?,error=?,started_at=?,"
                            + "completed_at=?,updated_at=? WHERE workflow_id=? AND id=?")) {
                s.setString(1, task.status());
                s.setInt(2, task.attempts());
                s.setString(3, task.evidence());
                s.setString(4, task.error());
                s.setString(5, task.startedAt() != null ? task.startedAt().toString() : null);
                s.setString(6, task.completedAt() != null ? task.completedAt().toString() : null);
                s.setString(7, task.updatedAt().toString());
                s.setString(8, task.workflowId());
                s.setString(9, task.id());
                s.executeUpdate();
            }
        });
        return tasks(task.workflowId()).stream().filter(t -> t.id().equals(task.id()))
                .findFirst().orElse(task);
    }

    @Override
    public List<EtoTask> tasks(String workflowId) {
        return database.query(connection -> {
            List<EtoTask> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_tasks WHERE workflow_id=? ORDER BY id ASC")) {
                s.setString(1, workflowId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        list.add(mapTask(rs));
                    }
                }
            }
            return list;
        });
    }

    @Override
    public void replaceTests(String workflowId, List<EtoTestPlanItem> tests) {
        database.inTransaction(connection -> {
            try (PreparedStatement del = connection.prepareStatement(
                    "DELETE FROM eto_tests WHERE workflow_id=?")) {
                del.setString(1, workflowId);
                del.executeUpdate();
            }
            for (EtoTestPlanItem t : tests) {
                try (PreparedStatement s = connection.prepareStatement(
                        "INSERT INTO eto_tests(id,workflow_id,requirement_id,task_id,test_type,"
                                + "description,command,expected,status,evidence,attempts,"
                                + "created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    s.setString(1, t.id());
                    s.setString(2, t.workflowId());
                    s.setString(3, t.requirementId());
                    s.setString(4, t.taskId());
                    s.setString(5, t.testType());
                    s.setString(6, t.description());
                    s.setString(7, t.command());
                    s.setString(8, t.expected());
                    s.setString(9, t.status());
                    s.setString(10, t.evidence());
                    s.setInt(11, t.attempts());
                    s.setString(12, t.createdAt().toString());
                    s.setString(13, t.updatedAt().toString());
                    s.executeUpdate();
                }
            }
        });
    }

    @Override
    public EtoTestPlanItem updateTest(EtoTestPlanItem test) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE eto_tests SET status=?,evidence=?,attempts=?,updated_at=?"
                            + " WHERE workflow_id=? AND id=?")) {
                s.setString(1, test.status());
                s.setString(2, test.evidence());
                s.setInt(3, test.attempts());
                s.setString(4, test.updatedAt().toString());
                s.setString(5, test.workflowId());
                s.setString(6, test.id());
                s.executeUpdate();
            }
        });
        return test;
    }

    @Override
    public List<EtoTestPlanItem> tests(String workflowId) {
        return database.query(connection -> {
            List<EtoTestPlanItem> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_tests WHERE workflow_id=? ORDER BY id ASC")) {
                s.setString(1, workflowId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        list.add(new EtoTestPlanItem(rs.getString("id"),
                                rs.getString("workflow_id"), rs.getString("requirement_id"),
                                rs.getString("task_id"), rs.getString("test_type"),
                                rs.getString("description"), rs.getString("command"),
                                rs.getString("expected"), rs.getString("status"),
                                rs.getString("evidence"), rs.getInt("attempts"),
                                Instant.parse(rs.getString("created_at")),
                                Instant.parse(rs.getString("updated_at"))));
                    }
                }
            }
            return list;
        });
    }

    @Override
    public EtoResourceLease recordLease(EtoResourceLease lease) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO eto_resource_leases(id,workflow_id,task_id,resource_type,"
                            + "requested,granted,unit,state,lease_expires_at,created_at,"
                            + "released_at,details) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, lease.id());
                s.setString(2, lease.workflowId());
                s.setString(3, lease.taskId());
                s.setString(4, lease.resourceType());
                s.setDouble(5, lease.requested());
                s.setDouble(6, lease.granted());
                s.setString(7, lease.unit());
                s.setString(8, lease.state());
                s.setString(9, lease.leaseExpiresAt() != null
                        ? lease.leaseExpiresAt().toString() : null);
                s.setString(10, lease.createdAt().toString());
                s.setString(11, lease.releasedAt() != null
                        ? lease.releasedAt().toString() : null);
                s.setString(12, lease.details());
                s.executeUpdate();
            }
        });
        return lease;
    }

    @Override
    public EtoResourceLease updateLease(EtoResourceLease lease) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE eto_resource_leases SET state=?,granted=?,lease_expires_at=?,"
                            + "released_at=?,details=? WHERE id=?")) {
                s.setString(1, lease.state());
                s.setDouble(2, lease.granted());
                s.setString(3, lease.leaseExpiresAt() != null
                        ? lease.leaseExpiresAt().toString() : null);
                s.setString(4, lease.releasedAt() != null
                        ? lease.releasedAt().toString() : null);
                s.setString(5, lease.details());
                s.setString(6, lease.id());
                s.executeUpdate();
            }
        });
        return lease;
    }

    @Override
    public List<EtoResourceLease> leases(String workflowId) {
        return database.query(connection -> {
            List<EtoResourceLease> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_resource_leases WHERE workflow_id=? ORDER BY created_at ASC")) {
                s.setString(1, workflowId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        list.add(mapLease(rs));
                    }
                }
            }
            return list;
        });
    }

    @Override
    public List<EtoResourceLease> activeLeases() {
        return database.query(connection -> {
            List<EtoResourceLease> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_resource_leases WHERE state=? ORDER BY created_at ASC")) {
                s.setString(1, EtoResourceLease.ACTIVE);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) list.add(mapLease(rs));
                }
            }
            return list;
        });
    }

    @Override
    public List<EtoResourceLease> allLeases() {
        return database.query(connection -> {
            List<EtoResourceLease> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_resource_leases ORDER BY created_at ASC")) {
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) list.add(mapLease(rs));
                }
            }
            return list;
        });
    }

    @Override
    public void replaceAcceptance(String workflowId,
                                  List<EtoAcceptanceCriterion> criteria) {
        database.inTransaction(connection -> {
            try (PreparedStatement del = connection.prepareStatement(
                    "DELETE FROM eto_acceptance WHERE workflow_id=?")) {
                del.setString(1, workflowId);
                del.executeUpdate();
            }
            for (EtoAcceptanceCriterion c : criteria) {
                try (PreparedStatement s = connection.prepareStatement(
                        "INSERT INTO eto_acceptance(id,workflow_id,requirement_id,criterion,"
                                + "mandatory,status,evidence,verified_at) VALUES (?,?,?,?,?,?,?,?)")) {
                    s.setString(1, c.id());
                    s.setString(2, c.workflowId());
                    s.setString(3, c.requirementId());
                    s.setString(4, c.criterion());
                    s.setInt(5, c.mandatory() ? 1 : 0);
                    s.setString(6, c.status());
                    s.setString(7, c.evidence());
                    s.setString(8, c.verifiedAt() != null ? c.verifiedAt().toString() : null);
                    s.executeUpdate();
                }
            }
        });
    }

    @Override
    public EtoAcceptanceCriterion updateAcceptance(EtoAcceptanceCriterion criterion) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE eto_acceptance SET status=?,evidence=?,verified_at=?"
                            + " WHERE workflow_id=? AND id=?")) {
                s.setString(1, criterion.status());
                s.setString(2, criterion.evidence());
                s.setString(3, criterion.verifiedAt() != null
                        ? criterion.verifiedAt().toString() : null);
                s.setString(4, criterion.workflowId());
                s.setString(5, criterion.id());
                s.executeUpdate();
            }
        });
        return criterion;
    }

    @Override
    public List<EtoAcceptanceCriterion> acceptance(String workflowId) {
        return database.query(connection -> {
            List<EtoAcceptanceCriterion> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM eto_acceptance WHERE workflow_id=? ORDER BY id ASC")) {
                s.setString(1, workflowId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        list.add(new EtoAcceptanceCriterion(rs.getString("id"),
                                rs.getString("workflow_id"), rs.getString("requirement_id"),
                                rs.getString("criterion"), rs.getInt("mandatory") != 0,
                                rs.getString("status"), rs.getString("evidence"),
                                parseInstant(rs.getString("verified_at"))));
                    }
                }
            }
            return list;
        });
    }

    @Override
    public void appendEvent(String workflowId, String type, String dataJson) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO eto_events(id,workflow_id,type,data_json,created_at)"
                            + " VALUES (?,?,?,?,?)")) {
                s.setString(1, UUID.randomUUID().toString());
                s.setString(2, workflowId);
                s.setString(3, type);
                s.setString(4, dataJson == null || dataJson.isBlank() ? "{}" : dataJson);
                s.setString(5, Instant.now().toString());
                s.executeUpdate();
            }
        });
    }

    @Override
    public List<String> events(String workflowId) {
        return database.query(connection -> {
            List<String> list = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT type,data_json,created_at FROM eto_events WHERE workflow_id=?"
                            + " ORDER BY created_at ASC")) {
                s.setString(1, workflowId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        list.add("{\"type\":\"" + escape(rs.getString("type"))
                                + "\",\"data\":" + rs.getString("data_json")
                                + ",\"at\":\"" + rs.getString("created_at") + "\"}");
                    }
                }
            }
            return list;
        });
    }

    // ---- mapping/helpers ----

    private void bindWorkflow(PreparedStatement s, EtoWorkflow w) throws SQLException {
        s.setString(1, w.id());
        s.setString(2, w.title());
        s.setString(3, w.assignment());
        s.setString(4, w.workspaceId());
        s.setString(5, w.sessionId());
        s.setString(6, w.providerId());
        s.setString(7, w.modelId());
        s.setString(8, w.state());
        s.setString(9, w.stage());
        s.setInt(10, w.cycle());
        s.setString(11, w.completionStatus());
        s.setString(12, w.report());
        s.setString(13, w.businessAnalysis());
        s.setString(14, w.technicalDesign());
        s.setString(15, w.discoveryJson());
        s.setString(16, w.planJson());
        s.setString(17, w.resourcePlanJson());
        s.setString(18, w.currentTaskId());
        s.setString(19, w.blocker());
        s.setString(20, w.lastError());
        s.setString(21, w.createdAt().toString());
        s.setString(22, w.updatedAt().toString());
    }

    private static EtoWorkflow mapWorkflow(ResultSet rs) throws SQLException {
        return new EtoWorkflow(rs.getString("id"), rs.getString("title"),
                rs.getString("assignment"), rs.getString("workspace_id"),
                rs.getString("session_id"), rs.getString("provider_id"),
                rs.getString("model_id"), rs.getString("state"), rs.getString("stage"),
                rs.getInt("cycle"), rs.getString("completion_status"),
                rs.getString("report"), rs.getString("business_analysis"),
                rs.getString("technical_design"), rs.getString("discovery_json"),
                rs.getString("plan_json"), rs.getString("resource_plan_json"),
                rs.getString("current_task_id"), rs.getString("blocker"),
                rs.getString("last_error"), Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")));
    }

    private static EtoClarification mapClarification(ResultSet rs) throws SQLException {
        return new EtoClarification(rs.getString("id"), rs.getString("workflow_id"),
                rs.getString("kind"), rs.getInt("blocking") != 0,
                rs.getString("question"), rs.getString("reason"), rs.getString("answer"),
                rs.getString("status"), Instant.parse(rs.getString("created_at")),
                parseInstant(rs.getString("answered_at")));
    }

    private EtoTask mapTask(ResultSet rs) throws SQLException {
        return new EtoTask(rs.getString("id"), rs.getString("workflow_id"),
                rs.getString("parent_task_id"), rs.getString("title"),
                rs.getString("description"), rs.getString("role"),
                list(rs.getString("dependencies_json")), list(rs.getString("requirement_ids_json")),
                rs.getString("affected_repository"), list(rs.getString("affected_modules_json")),
                rs.getString("expected_changes"), list(rs.getString("required_tools_json")),
                list(rs.getString("required_skills_json")),
                list(rs.getString("required_resources_json")), rs.getString("complexity"),
                rs.getString("risk"), rs.getString("implementation_strategy"),
                rs.getString("verification_procedure"), rs.getString("acceptance_criteria"),
                list(rs.getString("deliverables_json")), rs.getString("status"),
                rs.getInt("attempts"), rs.getString("evidence"), rs.getString("error"),
                parseInstant(rs.getString("started_at")),
                parseInstant(rs.getString("completed_at")),
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")));
    }

    private static EtoResourceLease mapLease(ResultSet rs) throws SQLException {
        return new EtoResourceLease(rs.getString("id"), rs.getString("workflow_id"),
                rs.getString("task_id"), rs.getString("resource_type"),
                rs.getDouble("requested"), rs.getDouble("granted"), rs.getString("unit"),
                rs.getString("state"), parseInstant(rs.getString("lease_expires_at")),
                Instant.parse(rs.getString("created_at")),
                parseInstant(rs.getString("released_at")), rs.getString("details"));
    }

    private String json(List<String> values) {
        try {
            return mapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> list(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return mapper.readValue(json, new TypeReference<List<String>>() { });
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Instant parseInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }
}
