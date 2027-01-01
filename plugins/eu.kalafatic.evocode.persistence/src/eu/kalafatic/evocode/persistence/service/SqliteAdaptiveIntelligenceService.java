package eu.kalafatic.evocode.persistence.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.core.intelligence.AssumptionSpec;
import eu.kalafatic.evocode.core.intelligence.ContextSnapshot;
import eu.kalafatic.evocode.core.intelligence.EvolutionOpportunity;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.intelligence.HypothesisRecord;
import eu.kalafatic.evocode.core.intelligence.IntentSpec;
import eu.kalafatic.evocode.core.intelligence.OpenQuestionSpec;
import eu.kalafatic.evocode.core.intelligence.PlanRevision;
import eu.kalafatic.evocode.core.intelligence.ProgressSnapshot;
import eu.kalafatic.evocode.core.intelligence.RequirementSpec;
import eu.kalafatic.evocode.core.intelligence.StrategyDecision;
import eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** SQLite-backed durable store for unified adaptive-harness intelligence artifacts. */
public final class SqliteAdaptiveIntelligenceService implements AdaptiveIntelligenceService {

    private final SqliteDatabaseManager database;
    private final ObjectMapper mapper = new ObjectMapper();

    public SqliteAdaptiveIntelligenceService(SqliteDatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override
    public IntentSpec saveIntent(IntentSpec intent) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO intent_specs(id, session_id, task, objective, expected_outcome,"
                            + " task_class, complexity, ambiguity, confidence, status,"
                            + " requirements_json, assumptions_json, open_questions_json,"
                            + " provenance, created_at, updated_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
                            + " ON CONFLICT(id) DO UPDATE SET task=excluded.task,"
                            + " objective=excluded.objective, expected_outcome=excluded.expected_outcome,"
                            + " task_class=excluded.task_class, complexity=excluded.complexity,"
                            + " ambiguity=excluded.ambiguity, confidence=excluded.confidence,"
                            + " status=excluded.status, requirements_json=excluded.requirements_json,"
                            + " assumptions_json=excluded.assumptions_json,"
                            + " open_questions_json=excluded.open_questions_json,"
                            + " provenance=excluded.provenance, updated_at=excluded.updated_at")) {
                s.setString(1, intent.id());
                s.setString(2, intent.sessionId());
                s.setString(3, intent.task());
                s.setString(4, intent.objective());
                s.setString(5, intent.expectedOutcome());
                s.setString(6, intent.taskClass());
                s.setInt(7, intent.complexity());
                s.setDouble(8, intent.ambiguity());
                s.setDouble(9, intent.confidence());
                s.setString(10, intent.status());
                s.setString(11, mapper.writeValueAsString(intent.requirements()));
                s.setString(12, mapper.writeValueAsString(intent.assumptions()));
                s.setString(13, mapper.writeValueAsString(intent.openQuestions()));
                s.setString(14, intent.provenance());
                s.setLong(15, intent.createdAtEpochMs());
                s.setLong(16, intent.updatedAtEpochMs());
                s.executeUpdate();
            }
        });
        return intent;
    }

    @Override
    public Optional<IntentSpec> latestIntent(String sessionId) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM intent_specs WHERE session_id = ?"
                            + " ORDER BY updated_at DESC, created_at DESC LIMIT 1")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<IntentSpec>empty();
                    }
                    return Optional.of(new IntentSpec(
                            rs.getString("id"), rs.getString("session_id"),
                            rs.getString("task"), rs.getString("objective"),
                            rs.getString("expected_outcome"), rs.getString("task_class"),
                            rs.getInt("complexity"), rs.getDouble("ambiguity"),
                            rs.getDouble("confidence"), rs.getString("status"),
                            readList(rs.getString("requirements_json"),
                                    new TypeReference<List<RequirementSpec>>() { }),
                            readList(rs.getString("assumptions_json"),
                                    new TypeReference<List<AssumptionSpec>>() { }),
                            readList(rs.getString("open_questions_json"),
                                    new TypeReference<List<OpenQuestionSpec>>() { }),
                            rs.getString("provenance"),
                            rs.getLong("created_at"), rs.getLong("updated_at")));
                }
            }
        });
    }

    @Override
    public StrategyDecision saveStrategyDecision(StrategyDecision decision) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO strategy_decisions(id, session_id, strategy, task_class,"
                            + " complexity, ambiguity, evolution_pressure, opportunity_score,"
                            + " reason, plan_summary, created_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, decision.id());
                s.setString(2, decision.sessionId());
                s.setString(3, decision.strategy().name());
                s.setString(4, decision.taskClass());
                s.setInt(5, decision.complexity());
                s.setDouble(6, decision.ambiguity());
                s.setInt(7, decision.evolutionPressure());
                s.setDouble(8, decision.opportunityScore());
                s.setString(9, decision.reason());
                s.setString(10, decision.planSummary());
                s.setLong(11, decision.createdAtEpochMs());
                s.executeUpdate();
            }
        });
        return decision;
    }

    @Override
    public List<StrategyDecision> strategyDecisions(String sessionId) {
        return database.query(connection -> {
            List<StrategyDecision> out = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM strategy_decisions WHERE session_id = ? ORDER BY created_at ASC")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        ExecutionStrategy strategy;
                        try {
                            strategy = ExecutionStrategy.valueOf(rs.getString("strategy"));
                        } catch (Exception e) {
                            strategy = ExecutionStrategy.DIRECT;
                        }
                        out.add(new StrategyDecision(rs.getString("id"), rs.getString("session_id"),
                                strategy, rs.getString("task_class"), rs.getInt("complexity"),
                                rs.getDouble("ambiguity"), rs.getInt("evolution_pressure"),
                                rs.getDouble("opportunity_score"), rs.getString("reason"),
                                rs.getString("plan_summary"), rs.getLong("created_at")));
                    }
                }
            }
            return out;
        });
    }

    @Override
    public EvolutionOpportunity saveOpportunity(EvolutionOpportunity opportunity) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO evolution_opportunities(id, session_id, score, uncertainty,"
                            + " alternative_count, expected_improvement, experiment_cost,"
                            + " measurability, wrong_choice_risk, resources_available,"
                            + " historical_evidence, reasons_json, created_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)"
                            + " ON CONFLICT(id) DO UPDATE SET score=excluded.score,"
                            + " uncertainty=excluded.uncertainty, alternative_count=excluded.alternative_count,"
                            + " expected_improvement=excluded.expected_improvement,"
                            + " experiment_cost=excluded.experiment_cost, measurability=excluded.measurability,"
                            + " wrong_choice_risk=excluded.wrong_choice_risk,"
                            + " resources_available=excluded.resources_available,"
                            + " historical_evidence=excluded.historical_evidence,"
                            + " reasons_json=excluded.reasons_json")) {
                s.setString(1, opportunity.id());
                s.setString(2, opportunity.sessionId());
                s.setDouble(3, opportunity.score());
                s.setDouble(4, opportunity.uncertainty());
                s.setInt(5, opportunity.alternativeCount());
                s.setDouble(6, opportunity.expectedImprovement());
                s.setDouble(7, opportunity.experimentCost());
                s.setDouble(8, opportunity.measurability());
                s.setDouble(9, opportunity.wrongChoiceRisk());
                s.setDouble(10, opportunity.resourcesAvailable());
                s.setDouble(11, opportunity.historicalEvidence());
                s.setString(12, mapper.writeValueAsString(opportunity.reasons()));
                s.setLong(13, opportunity.createdAtEpochMs());
                s.executeUpdate();
            }
        });
        return opportunity;
    }

    @Override
    public List<EvolutionOpportunity> opportunities(String sessionId) {
        return database.query(connection -> {
            List<EvolutionOpportunity> out = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM evolution_opportunities WHERE session_id = ? ORDER BY created_at ASC")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        out.add(new EvolutionOpportunity(rs.getString("id"),
                                rs.getString("session_id"), rs.getDouble("score"),
                                rs.getDouble("uncertainty"), rs.getInt("alternative_count"),
                                rs.getDouble("expected_improvement"),
                                rs.getDouble("experiment_cost"), rs.getDouble("measurability"),
                                rs.getDouble("wrong_choice_risk"),
                                rs.getDouble("resources_available"),
                                rs.getDouble("historical_evidence"),
                                readList(rs.getString("reasons_json"),
                                        new TypeReference<List<String>>() { }),
                                rs.getLong("created_at")));
                    }
                }
            }
            return out;
        });
    }

    @Override
    public ExplorationBudget saveBudget(ExplorationBudget budget) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO exploration_budgets(id, session_id, evolution_pressure,"
                            + " max_candidates, max_generations, max_parallel_agents,"
                            + " max_model_requests, max_tokens, max_elapsed_seconds,"
                            + " max_cpu_percent, max_gpu_memory_mb, max_host_memory_mb,"
                            + " used_candidates, used_generations, used_parallel_agents,"
                            + " used_model_requests, used_tokens, used_elapsed_seconds,"
                            + " used_prompt_tokens, used_completion_tokens, used_reasoning_tokens,"
                            + " status, stop_reason, created_at, updated_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
                            + " ON CONFLICT(id) DO UPDATE SET evolution_pressure=excluded.evolution_pressure,"
                            + " max_candidates=excluded.max_candidates, max_generations=excluded.max_generations,"
                            + " max_parallel_agents=excluded.max_parallel_agents,"
                            + " max_model_requests=excluded.max_model_requests, max_tokens=excluded.max_tokens,"
                            + " max_elapsed_seconds=excluded.max_elapsed_seconds,"
                            + " max_cpu_percent=excluded.max_cpu_percent, max_gpu_memory_mb=excluded.max_gpu_memory_mb,"
                            + " max_host_memory_mb=excluded.max_host_memory_mb,"
                            + " used_candidates=excluded.used_candidates, used_generations=excluded.used_generations,"
                            + " used_parallel_agents=excluded.used_parallel_agents,"
                            + " used_model_requests=excluded.used_model_requests, used_tokens=excluded.used_tokens,"
                            + " used_elapsed_seconds=excluded.used_elapsed_seconds,"
                            + " used_prompt_tokens=excluded.used_prompt_tokens,"
                            + " used_completion_tokens=excluded.used_completion_tokens,"
                            + " used_reasoning_tokens=excluded.used_reasoning_tokens, status=excluded.status,"
                            + " stop_reason=excluded.stop_reason, updated_at=excluded.updated_at")) {
                s.setString(1, budget.id());
                s.setString(2, budget.sessionId());
                s.setInt(3, budget.evolutionPressure());
                s.setInt(4, budget.maxCandidates());
                s.setInt(5, budget.maxGenerations());
                s.setInt(6, budget.maxParallelAgents());
                s.setInt(7, budget.maxModelRequests());
                s.setLong(8, budget.maxTokens());
                s.setLong(9, budget.maxElapsedSeconds());
                s.setDouble(10, budget.maxCpuPercent());
                s.setDouble(11, budget.maxGpuMemoryMb());
                s.setDouble(12, budget.maxHostMemoryMb());
                s.setInt(13, budget.usedCandidates());
                s.setInt(14, budget.usedGenerations());
                s.setInt(15, budget.usedParallelAgents());
                s.setInt(16, budget.usedModelRequests());
                s.setLong(17, budget.usedTokens());
                s.setLong(18, budget.usedElapsedSeconds());
                s.setLong(19, budget.usedPromptTokens());
                s.setLong(20, budget.usedCompletionTokens());
                s.setLong(21, budget.usedReasoningTokens());
                s.setString(22, budget.status());
                s.setString(23, budget.stopReason());
                s.setLong(24, budget.createdAtEpochMs());
                s.setLong(25, budget.updatedAtEpochMs());
                s.executeUpdate();
            }
        });
        return budget;
    }

    @Override
    public Optional<ExplorationBudget> latestBudget(String sessionId) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM exploration_budgets WHERE session_id = ?"
                            + " ORDER BY updated_at DESC, created_at DESC LIMIT 1")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<ExplorationBudget>empty();
                    }
                    return Optional.of(new ExplorationBudget(rs.getString("id"),
                            rs.getString("session_id"), rs.getInt("evolution_pressure"),
                            rs.getInt("max_candidates"), rs.getInt("max_generations"),
                            rs.getInt("max_parallel_agents"), rs.getInt("max_model_requests"),
                            rs.getLong("max_tokens"), rs.getLong("max_elapsed_seconds"),
                            rs.getDouble("max_cpu_percent"), rs.getDouble("max_gpu_memory_mb"),
                            rs.getDouble("max_host_memory_mb"), rs.getInt("used_candidates"),
                            rs.getInt("used_generations"), rs.getInt("used_parallel_agents"),
                            rs.getInt("used_model_requests"), rs.getLong("used_tokens"),
                            rs.getLong("used_elapsed_seconds"),
                            rs.getLong("used_prompt_tokens"),
                            rs.getLong("used_completion_tokens"),
                            rs.getLong("used_reasoning_tokens"),
                            rs.getString("status"),
                            rs.getString("stop_reason"), rs.getLong("created_at"),
                            rs.getLong("updated_at")));
                }
            }
        });
    }

    @Override
    public ProgressSnapshot saveProgress(ProgressSnapshot snapshot) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO progress_snapshots(id, session_id, sequence,"
                            + " workspace_fingerprint, build_status, test_status,"
                            + " evaluation_verdict, findings_hash, plan_revision,"
                            + " signals_json, no_progress_count, action, rationale, created_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, snapshot.id());
                s.setString(2, snapshot.sessionId());
                s.setInt(3, snapshot.sequence());
                s.setString(4, snapshot.workspaceFingerprint());
                s.setString(5, snapshot.buildStatus());
                s.setString(6, snapshot.testStatus());
                s.setString(7, snapshot.evaluationVerdict());
                s.setString(8, snapshot.findingsHash());
                s.setInt(9, snapshot.planRevision());
                s.setString(10, mapper.writeValueAsString(snapshot.signals()));
                s.setInt(11, snapshot.noProgressCount());
                s.setString(12, snapshot.action());
                s.setString(13, snapshot.rationale());
                s.setLong(14, snapshot.createdAtEpochMs());
                s.executeUpdate();
            }
        });
        return snapshot;
    }

    @Override
    public List<ProgressSnapshot> progress(String sessionId) {
        return database.query(connection -> {
            List<ProgressSnapshot> out = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM progress_snapshots WHERE session_id = ? ORDER BY sequence ASC")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        out.add(new ProgressSnapshot(rs.getString("id"),
                                rs.getString("session_id"), rs.getInt("sequence"),
                                rs.getString("workspace_fingerprint"),
                                rs.getString("build_status"), rs.getString("test_status"),
                                rs.getString("evaluation_verdict"),
                                rs.getString("findings_hash"), rs.getInt("plan_revision"),
                                readList(rs.getString("signals_json"),
                                        new TypeReference<List<String>>() { }),
                                rs.getInt("no_progress_count"), rs.getString("action"),
                                rs.getString("rationale"), rs.getLong("created_at")));
                    }
                }
            }
            return out;
        });
    }

    @Override
    public HypothesisRecord saveHypothesis(HypothesisRecord hypothesis) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO reasoning_hypotheses(id, session_id, statement, predictions,"
                            + " status, confidence, evidence, parent_id, created_at, updated_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?)"
                            + " ON CONFLICT(id) DO UPDATE SET predictions=excluded.predictions,"
                            + " status=excluded.status, confidence=excluded.confidence,"
                            + " evidence=excluded.evidence, parent_id=excluded.parent_id,"
                            + " updated_at=excluded.updated_at")) {
                s.setString(1, hypothesis.id());
                s.setString(2, hypothesis.sessionId());
                s.setString(3, hypothesis.statement());
                s.setString(4, hypothesis.predictions());
                s.setString(5, hypothesis.status());
                s.setDouble(6, hypothesis.confidence());
                s.setString(7, hypothesis.evidence());
                s.setString(8, hypothesis.parentId());
                s.setLong(9, hypothesis.createdAtEpochMs());
                s.setLong(10, hypothesis.updatedAtEpochMs());
                s.executeUpdate();
            }
        });
        return hypothesis;
    }

    @Override
    public List<HypothesisRecord> hypotheses(String sessionId) {
        return database.query(connection -> {
            List<HypothesisRecord> out = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM reasoning_hypotheses WHERE session_id = ? ORDER BY created_at ASC")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        out.add(new HypothesisRecord(rs.getString("id"),
                                rs.getString("session_id"), rs.getString("statement"),
                                rs.getString("predictions"), rs.getString("status"),
                                rs.getDouble("confidence"), rs.getString("evidence"),
                                rs.getString("parent_id"), rs.getLong("created_at"),
                                rs.getLong("updated_at")));
                    }
                }
            }
            return out;
        });
    }

    @Override
    public ContextSnapshot saveContextSnapshot(ContextSnapshot snapshot) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO context_snapshots(id, session_id, agent_run_id, scope,"
                            + " estimated_tokens, dropped_messages, truncated_messages,"
                            + " source_summaries_json, conflicts_json, stale_items_json, created_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, snapshot.id());
                s.setString(2, snapshot.sessionId());
                s.setString(3, snapshot.agentRunId());
                s.setString(4, snapshot.scope());
                s.setInt(5, snapshot.estimatedTokens());
                s.setInt(6, snapshot.droppedMessages());
                s.setInt(7, snapshot.truncatedMessages());
                s.setString(8, mapper.writeValueAsString(snapshot.sourceSummaries()));
                s.setString(9, mapper.writeValueAsString(snapshot.conflicts()));
                s.setString(10, mapper.writeValueAsString(snapshot.staleItems()));
                s.setLong(11, snapshot.createdAtEpochMs());
                s.executeUpdate();
            }
        });
        return snapshot;
    }

    @Override
    public List<ContextSnapshot> contextSnapshots(String sessionId) {
        return database.query(connection -> {
            List<ContextSnapshot> out = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM context_snapshots WHERE session_id = ? ORDER BY created_at ASC")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        out.add(new ContextSnapshot(rs.getString("id"),
                                rs.getString("session_id"), rs.getString("agent_run_id"),
                                rs.getString("scope"), rs.getInt("estimated_tokens"),
                                rs.getInt("dropped_messages"),
                                rs.getInt("truncated_messages"),
                                readList(rs.getString("source_summaries_json"),
                                        new TypeReference<List<String>>() { }),
                                readList(rs.getString("conflicts_json"),
                                        new TypeReference<List<String>>() { }),
                                readList(rs.getString("stale_items_json"),
                                        new TypeReference<List<String>>() { }),
                                rs.getLong("created_at")));
                    }
                }
            }
            return out;
        });
    }

    @Override
    public PlanRevision savePlanRevision(PlanRevision revision) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO plan_revisions(id, session_id, workflow_id, revision, reason,"
                            + " preserved_task_ids_json, task_ids_json, plan_json, created_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, revision.id());
                s.setString(2, revision.sessionId());
                s.setString(3, revision.workflowId());
                s.setInt(4, revision.revision());
                s.setString(5, revision.reason());
                s.setString(6, mapper.writeValueAsString(revision.preservedTaskIds()));
                s.setString(7, mapper.writeValueAsString(revision.taskIds()));
                s.setString(8, revision.planJson());
                s.setLong(9, revision.createdAtEpochMs());
                s.executeUpdate();
            }
        });
        return revision;
    }

    @Override
    public List<PlanRevision> planRevisions(String sessionId) {
        return database.query(connection -> {
            List<PlanRevision> out = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM plan_revisions WHERE session_id = ? ORDER BY revision ASC")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        out.add(new PlanRevision(rs.getString("id"),
                                rs.getString("session_id"), rs.getString("workflow_id"),
                                rs.getInt("revision"), rs.getString("reason"),
                                readList(rs.getString("preserved_task_ids_json"),
                                        new TypeReference<List<String>>() { }),
                                readList(rs.getString("task_ids_json"),
                                        new TypeReference<List<String>>() { }),
                                rs.getString("plan_json"), rs.getLong("created_at")));
                    }
                }
            }
            return out;
        });
    }

    private <T> List<T> readList(String json, TypeReference<List<T>> type) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<T> value = mapper.readValue(json, type);
            return value == null ? List.of() : value;
        } catch (Exception e) {
            return List.of();
        }
    }
}
