package eu.kalafatic.evocode.persistence.db;

import eu.kalafatic.evocode.core.log.EvoCodeLog;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Forward-only, transactional schema migrations (family convention). Applied
 * sequentially inside one transaction per version; the {@code schema_version} table is
 * the single source of truth.
 */
public final class SchemaMigrationService {

    private final SqliteDatabaseManager database;

    public SchemaMigrationService(SqliteDatabaseManager database) {
        this.database = database;
    }

    /** Applies all pending migrations. Idempotent. */
    public void migrate() {
        int current = currentVersion();
        for (Migration migration : MIGRATIONS) {
            if (migration.version() <= current) {
                continue;
            }
            EvoCodeLog.info("persistence", "Applying database migration V" + migration.version());
            final Migration m = migration;
            database.inTransaction(connection -> {
                m.apply(connection);
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO schema_version(version, applied_at) VALUES (?, ?)")) {
                    statement.setInt(1, m.version());
                    statement.setString(2, Instant.now().toString());
                    statement.executeUpdate();
                }
            });
        }
    }

    /** Current schema version (0 for a fresh database). */
    public int currentVersion() {
        return database.query(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE IF NOT EXISTS schema_version("
                        + "version INTEGER PRIMARY KEY, applied_at TEXT NOT NULL)");
            }
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(
                         "SELECT MAX(version) FROM schema_version")) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        });
    }

    private interface Migration {
        int version();

        void apply(Connection connection) throws SQLException;
    }

    private static final List<Migration> MIGRATIONS = List.of(
            new Migration() {
                @Override
                public int version() {
                    return 1;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE workspaces("
                                + "id TEXT PRIMARY KEY,"
                                + "name TEXT NOT NULL,"
                                + "mode TEXT NOT NULL,"
                                + "root_path TEXT,"
                                + "created_at TEXT NOT NULL)");
                        s.execute("CREATE TABLE repositories("
                                + "id TEXT PRIMARY KEY,"
                                + "workspace_id TEXT NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,"
                                + "name TEXT NOT NULL,"
                                + "local_path TEXT NOT NULL,"
                                + "remote_url TEXT,"
                                + "branch TEXT,"
                                + "access_policy TEXT NOT NULL,"
                                + "added_at TEXT NOT NULL)");
                        s.execute("CREATE TABLE sessions("
                                + "id TEXT PRIMARY KEY,"
                                + "title TEXT NOT NULL,"
                                + "workspace_id TEXT NOT NULL,"
                                + "state TEXT NOT NULL,"
                                + "provider_id TEXT,"
                                + "model_id TEXT,"
                                + "agent_role TEXT,"
                                + "created_at TEXT NOT NULL,"
                                + "updated_at TEXT NOT NULL,"
                                + "metadata_json TEXT NOT NULL DEFAULT '{}')");
                        s.execute("CREATE TABLE messages("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "role TEXT NOT NULL,"
                                + "content TEXT NOT NULL,"
                                + "sequence INTEGER NOT NULL,"
                                + "timestamp TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_messages_session ON messages(session_id, sequence)");
                        s.execute("CREATE TABLE tool_calls("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "agent_run_id TEXT,"
                                + "tool_name TEXT NOT NULL,"
                                + "arguments_json TEXT NOT NULL,"
                                + "result_json TEXT,"
                                + "state TEXT NOT NULL,"
                                + "error_message TEXT,"
                                + "started_at TEXT NOT NULL,"
                                + "completed_at TEXT)");
                        s.execute("CREATE INDEX idx_tool_calls_session ON tool_calls(session_id)");
                        s.execute("CREATE TABLE agent_runs("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "role TEXT NOT NULL,"
                                + "provider_id TEXT,"
                                + "model_id TEXT,"
                                + "state TEXT NOT NULL,"
                                + "summary TEXT,"
                                + "started_at TEXT NOT NULL,"
                                + "completed_at TEXT)");
                        s.execute("CREATE TABLE events("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT,"
                                + "type TEXT NOT NULL,"
                                + "sequence INTEGER NOT NULL,"
                                + "timestamp TEXT NOT NULL,"
                                + "data_json TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_events_session ON events(session_id, sequence)");
                        s.execute("CREATE TABLE change_sets("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "repository_id TEXT NOT NULL,"
                                + "summary TEXT,"
                                + "created_at TEXT NOT NULL)");
                        s.execute("CREATE TABLE change_files("
                                + "change_set_id TEXT NOT NULL REFERENCES change_sets(id) ON DELETE CASCADE,"
                                + "path TEXT NOT NULL,"
                                + "status TEXT NOT NULL)");
                        s.execute("CREATE TABLE reviews("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "change_set_id TEXT NOT NULL,"
                                + "status TEXT NOT NULL,"
                                + "approver_id TEXT,"
                                + "comment TEXT,"
                                + "created_at TEXT NOT NULL,"
                                + "decided_at TEXT)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 2;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE process_executions("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "agent_run_id TEXT,"
                                + "tool_call_id TEXT,"
                                + "command TEXT NOT NULL,"
                                + "cwd TEXT,"
                                + "state TEXT NOT NULL,"
                                + "os_pid INTEGER,"
                                + "start_instant TEXT,"
                                + "exit_code INTEGER,"
                                + "label TEXT,"
                                + "started_at TEXT NOT NULL,"
                                + "ended_at TEXT)");
                        s.execute("CREATE INDEX idx_process_executions_session"
                                + " ON process_executions(session_id, started_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 3;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    try (Statement s = connection.createStatement()) {
                        s.execute("ALTER TABLE change_sets ADD COLUMN version INTEGER NOT NULL DEFAULT 0");
                        s.execute("ALTER TABLE change_sets ADD COLUMN predecessor_id TEXT");
                        s.execute("ALTER TABLE change_sets ADD COLUMN agent_run_id TEXT");
                        s.execute("ALTER TABLE change_sets ADD COLUMN state TEXT NOT NULL DEFAULT 'FINALIZED'");
                        s.execute("ALTER TABLE change_files ADD COLUMN old_path TEXT");
                        s.execute("ALTER TABLE change_files ADD COLUMN diff TEXT");
                        s.execute("CREATE TABLE verifications("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "change_set_id TEXT,"
                                + "verdict TEXT NOT NULL,"
                                + "evidence TEXT,"
                                + "created_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_verifications_session"
                                + " ON verifications(session_id, created_at)");
                        s.execute("CREATE INDEX idx_verifications_changeset"
                                + " ON verifications(change_set_id, created_at)");
                        s.execute("CREATE TABLE build_results("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "agent_run_id TEXT,"
                                + "change_set_id TEXT,"
                                + "kind TEXT NOT NULL,"
                                + "command TEXT,"
                                + "cwd TEXT,"
                                + "outcome TEXT NOT NULL,"
                                + "exit_code INTEGER,"
                                + "tests_run INTEGER,"
                                + "tests_failed INTEGER,"
                                + "tests_skipped INTEGER,"
                                + "output_ref TEXT,"
                                + "started_at TEXT NOT NULL,"
                                + "ended_at TEXT)");
                        s.execute("CREATE INDEX idx_build_results_session"
                                + " ON build_results(session_id, started_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 4;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE processes("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL UNIQUE,"
                                + "goal TEXT NOT NULL,"
                                + "state TEXT NOT NULL,"
                                + "understanding TEXT,"
                                + "current_strategy_id TEXT,"
                                + "created_at TEXT NOT NULL,"
                                + "updated_at TEXT NOT NULL)");
                        s.execute("CREATE TABLE strategies("
                                + "id TEXT PRIMARY KEY,"
                                + "process_id TEXT NOT NULL,"
                                + "parent_strategy_id TEXT,"
                                + "name TEXT NOT NULL,"
                                + "rationale TEXT,"
                                + "status TEXT NOT NULL,"
                                + "outcome TEXT,"
                                + "created_at TEXT NOT NULL,"
                                + "updated_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_strategies_process"
                                + " ON strategies(process_id, created_at)");
                        s.execute("CREATE TABLE decisions("
                                + "id TEXT PRIMARY KEY,"
                                + "process_id TEXT NOT NULL,"
                                + "session_id TEXT,"
                                + "kind TEXT NOT NULL,"
                                + "summary TEXT NOT NULL,"
                                + "evidence TEXT,"
                                + "alternatives TEXT,"
                                + "created_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_decisions_process"
                                + " ON decisions(process_id, created_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 5;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Connect the build_results table (created in V3) to the repository a
                    // build/test executed against, so verification evidence is attributable
                    // to a specific repository.
                    try (Statement s = connection.createStatement()) {
                        s.execute("ALTER TABLE build_results ADD COLUMN repository_id TEXT");
                        s.execute("CREATE INDEX idx_build_results_repo"
                                + " ON build_results(session_id, repository_id, started_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 6;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Durable structured handoffs: append-only continuation checkpoints.
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE handoffs("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "process_id TEXT,"
                                + "agent_run_id TEXT,"
                                + "objective TEXT NOT NULL DEFAULT '',"
                                + "state TEXT,"
                                + "completed_work TEXT,"
                                + "remaining_work TEXT,"
                                + "decisions TEXT,"
                                + "modified_files TEXT,"
                                + "known_problems TEXT,"
                                + "constraints TEXT,"
                                + "recommended_next_action TEXT,"
                                + "created_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_handoffs_session"
                                + " ON handoffs(session_id, created_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 7;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Durable delegated sub-agent executions: the multi-agent execution
                    // graph (parent/child via parent_agent_run_id, dependencies, ownership).
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE delegations("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "parent_agent_run_id TEXT,"
                                + "role TEXT NOT NULL,"
                                + "task TEXT NOT NULL,"
                                + "provider_id TEXT,"
                                + "model_id TEXT,"
                                + "state TEXT NOT NULL,"
                                + "dependencies TEXT,"
                                + "owned_resources TEXT,"
                                + "result TEXT,"
                                + "error TEXT,"
                                + "started_at TEXT,"
                                + "completed_at TEXT)");
                        s.execute("CREATE INDEX idx_delegations_session"
                                + " ON delegations(session_id, started_at)");
                        s.execute("CREATE INDEX idx_delegations_parent"
                                + " ON delegations(parent_agent_run_id, started_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 8;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Durable experience memory: validated success patterns and failed
                    // approaches retrieved before strategy selection.
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE experiences("
                                + "id TEXT PRIMARY KEY,"
                                + "kind TEXT NOT NULL,"
                                + "key TEXT NOT NULL DEFAULT '',"
                                + "content TEXT NOT NULL DEFAULT '',"
                                + "evidence TEXT,"
                                + "success INTEGER NOT NULL DEFAULT 0,"
                                + "verified INTEGER NOT NULL DEFAULT 0,"
                                + "session_id TEXT,"
                                + "created_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_experiences_kind"
                                + " ON experiences(kind, created_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 9;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Durable model-performance history for adaptive routing/substitution.
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE model_performance("
                                + "id TEXT PRIMARY KEY,"
                                + "provider_id TEXT NOT NULL,"
                                + "model_id TEXT NOT NULL,"
                                + "session_id TEXT,"
                                + "agent_run_id TEXT,"
                                + "role TEXT,"
                                + "success INTEGER NOT NULL DEFAULT 0,"
                                + "evaluation_verdict TEXT,"
                                + "duration_ms INTEGER NOT NULL DEFAULT 0,"
                                + "tool_calls INTEGER NOT NULL DEFAULT 0,"
                                + "error TEXT,"
                                + "recorded_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_model_performance_model"
                                + " ON model_performance(provider_id, model_id, recorded_at)");
                        s.execute("CREATE INDEX idx_model_performance_session"
                                + " ON model_performance(session_id, recorded_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 10;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Experience confidence: how much the observed outcome supports reusing
                    // this experience item (rises on a good outcome, falls on a bad one).
                    try (Statement s = connection.createStatement()) {
                        s.execute("ALTER TABLE experiences ADD COLUMN confidence REAL"
                                + " NOT NULL DEFAULT 0.5");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 11;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Delegation recovery: persist the delegation's own agent-run id so an
                    // interrupted delegation can be reconciled against its agent run.
                    try (Statement s = connection.createStatement()) {
                        s.execute("ALTER TABLE delegations ADD COLUMN agent_run_id TEXT");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 12;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Experience provenance: how the item was established (independently
                    // evaluated, human-accepted, or merely observed).
                    try (Statement s = connection.createStatement()) {
                        s.execute("ALTER TABLE experiences ADD COLUMN provenance TEXT"
                                + " NOT NULL DEFAULT 'OBSERVED'");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 13;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Evolutionary engineering candidates: independently developed
                    // solutions with isolated environments, lineage and selection state.
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE candidates("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "process_id TEXT,"
                                + "round INTEGER NOT NULL DEFAULT 0,"
                                + "parent_candidate_id TEXT,"
                                + "strategy_id TEXT,"
                                + "title TEXT NOT NULL DEFAULT '',"
                                + "approach TEXT,"
                                + "worktree_root TEXT,"
                                + "state TEXT NOT NULL DEFAULT 'PROPOSED',"
                                + "evaluation TEXT,"
                                + "created_at TEXT NOT NULL,"
                                + "updated_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_candidates_session"
                                + " ON candidates(session_id, round, created_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 14;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Interactive engineering interventions: user feedback bound to the
                    // session, candidate, ChangeSet and source revision.
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE interventions("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "kind TEXT NOT NULL DEFAULT 'COMMENT',"
                                + "content TEXT NOT NULL DEFAULT '',"
                                + "source_reference TEXT,"
                                + "target_candidate_id TEXT,"
                                + "target_change_set_id TEXT,"
                                + "status TEXT NOT NULL DEFAULT 'RECEIVED',"
                                + "decision TEXT,"
                                + "response TEXT,"
                                + "created_at TEXT NOT NULL,"
                                + "decided_at TEXT)");
                        s.execute("CREATE INDEX idx_interventions_session"
                                + " ON interventions(session_id, created_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 15;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Candidate baseline revision: the source revision a candidate branched
                    // from, used to detect conflicts during winner integration.
                    try (Statement s = connection.createStatement()) {
                        s.execute("ALTER TABLE candidates ADD COLUMN baseline_ref TEXT");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 16;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Structured user turns: the canonical message content stays in the
                    // message row; the originating structure (quotes, comments and
                    // attachment references) is preserved as JSON. Attachments are stored
                    // as durable artifacts referenced by stable ids, never inlined into
                    // the conversation database.
                    try (Statement s = connection.createStatement()) {
                        s.execute("ALTER TABLE messages ADD COLUMN metadata_json TEXT"
                                + " NOT NULL DEFAULT '{}'");
                        s.execute("CREATE TABLE attachments("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT REFERENCES sessions(id) ON DELETE CASCADE,"
                                + "filename TEXT NOT NULL,"
                                + "mime_type TEXT NOT NULL,"
                                + "size_bytes INTEGER NOT NULL,"
                                + "checksum TEXT NOT NULL,"
                                + "storage_path TEXT NOT NULL,"
                                + "text_content TEXT,"
                                + "status TEXT NOT NULL,"
                                + "error TEXT,"
                                + "created_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_attachments_session"
                                + " ON attachments(session_id, created_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 17;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Engineering Task Orchestration (ETO): durable workflow aggregate,
                    // requirements, clarifications/assumptions, task graph, test plan,
                    // resource leases, acceptance evidence and event history.
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE eto_workflows("
                                + "id TEXT PRIMARY KEY,"
                                + "title TEXT NOT NULL DEFAULT '',"
                                + "assignment TEXT NOT NULL,"
                                + "workspace_id TEXT,"
                                + "session_id TEXT,"
                                + "provider_id TEXT,"
                                + "model_id TEXT,"
                                + "state TEXT NOT NULL,"
                                + "stage TEXT NOT NULL,"
                                + "cycle INTEGER NOT NULL DEFAULT 0,"
                                + "completion_status TEXT NOT NULL DEFAULT '',"
                                + "report TEXT NOT NULL DEFAULT '',"
                                + "business_analysis TEXT NOT NULL DEFAULT '',"
                                + "technical_design TEXT NOT NULL DEFAULT '',"
                                + "discovery_json TEXT NOT NULL DEFAULT '{}',"
                                + "plan_json TEXT NOT NULL DEFAULT '{}',"
                                + "resource_plan_json TEXT NOT NULL DEFAULT '{}',"
                                + "current_task_id TEXT NOT NULL DEFAULT '',"
                                + "blocker TEXT NOT NULL DEFAULT '',"
                                + "last_error TEXT NOT NULL DEFAULT '',"
                                + "created_at TEXT NOT NULL,"
                                + "updated_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_eto_workflows_state ON eto_workflows(state, updated_at)");
                        s.execute("CREATE TABLE eto_requirements("
                                + "id TEXT NOT NULL,"
                                + "workflow_id TEXT NOT NULL REFERENCES eto_workflows(id) ON DELETE CASCADE,"
                                + "description TEXT NOT NULL,"
                                + "classification TEXT NOT NULL,"
                                + "acceptance_criterion TEXT NOT NULL DEFAULT '',"
                                + "clarification_status TEXT NOT NULL DEFAULT 'RESOLVED',"
                                + "traceability TEXT NOT NULL DEFAULT '',"
                                + "created_at TEXT NOT NULL,"
                                + "PRIMARY KEY(workflow_id, id))");
                        s.execute("CREATE INDEX idx_eto_requirements_workflow ON eto_requirements(workflow_id)");
                        s.execute("CREATE TABLE eto_clarifications("
                                + "id TEXT PRIMARY KEY,"
                                + "workflow_id TEXT NOT NULL REFERENCES eto_workflows(id) ON DELETE CASCADE,"
                                + "kind TEXT NOT NULL DEFAULT 'QUESTION',"
                                + "blocking INTEGER NOT NULL DEFAULT 0,"
                                + "question TEXT NOT NULL,"
                                + "reason TEXT NOT NULL DEFAULT '',"
                                + "answer TEXT NOT NULL DEFAULT '',"
                                + "status TEXT NOT NULL DEFAULT 'OPEN',"
                                + "created_at TEXT NOT NULL,"
                                + "answered_at TEXT)");
                        s.execute("CREATE INDEX idx_eto_clarifications_workflow ON eto_clarifications(workflow_id)");
                        s.execute("CREATE TABLE eto_tasks("
                                + "id TEXT NOT NULL,"
                                + "workflow_id TEXT NOT NULL REFERENCES eto_workflows(id) ON DELETE CASCADE,"
                                + "parent_task_id TEXT,"
                                + "title TEXT NOT NULL,"
                                + "description TEXT NOT NULL DEFAULT '',"
                                + "role TEXT NOT NULL DEFAULT 'BUILD',"
                                + "dependencies_json TEXT NOT NULL DEFAULT '[]',"
                                + "requirement_ids_json TEXT NOT NULL DEFAULT '[]',"
                                + "affected_repository TEXT NOT NULL DEFAULT '',"
                                + "affected_modules_json TEXT NOT NULL DEFAULT '[]',"
                                + "expected_changes TEXT NOT NULL DEFAULT '',"
                                + "required_tools_json TEXT NOT NULL DEFAULT '[]',"
                                + "required_skills_json TEXT NOT NULL DEFAULT '[]',"
                                + "required_resources_json TEXT NOT NULL DEFAULT '[]',"
                                + "complexity TEXT NOT NULL DEFAULT 'MEDIUM',"
                                + "risk TEXT NOT NULL DEFAULT 'MEDIUM',"
                                + "implementation_strategy TEXT NOT NULL DEFAULT '',"
                                + "verification_procedure TEXT NOT NULL DEFAULT '',"
                                + "acceptance_criteria TEXT NOT NULL DEFAULT '',"
                                + "deliverables_json TEXT NOT NULL DEFAULT '[]',"
                                + "status TEXT NOT NULL DEFAULT 'PENDING',"
                                + "attempts INTEGER NOT NULL DEFAULT 0,"
                                + "evidence TEXT NOT NULL DEFAULT '',"
                                + "error TEXT NOT NULL DEFAULT '',"
                                + "started_at TEXT,"
                                + "completed_at TEXT,"
                                + "created_at TEXT NOT NULL,"
                                + "updated_at TEXT NOT NULL,"
                                + "PRIMARY KEY(workflow_id, id))");
                        s.execute("CREATE INDEX idx_eto_tasks_workflow ON eto_tasks(workflow_id, status)");
                        s.execute("CREATE TABLE eto_tests("
                                + "id TEXT NOT NULL,"
                                + "workflow_id TEXT NOT NULL REFERENCES eto_workflows(id) ON DELETE CASCADE,"
                                + "requirement_id TEXT NOT NULL DEFAULT '',"
                                + "task_id TEXT NOT NULL DEFAULT '',"
                                + "test_type TEXT NOT NULL,"
                                + "description TEXT NOT NULL DEFAULT '',"
                                + "command TEXT NOT NULL DEFAULT '',"
                                + "expected TEXT NOT NULL DEFAULT '',"
                                + "status TEXT NOT NULL DEFAULT 'NOT_EXECUTED',"
                                + "evidence TEXT NOT NULL DEFAULT '',"
                                + "attempts INTEGER NOT NULL DEFAULT 0,"
                                + "created_at TEXT NOT NULL,"
                                + "updated_at TEXT NOT NULL,"
                                + "PRIMARY KEY(workflow_id, id))");
                        s.execute("CREATE INDEX idx_eto_tests_workflow ON eto_tests(workflow_id)");
                        s.execute("CREATE TABLE eto_resource_leases("
                                + "id TEXT PRIMARY KEY,"
                                + "workflow_id TEXT NOT NULL REFERENCES eto_workflows(id) ON DELETE CASCADE,"
                                + "task_id TEXT NOT NULL DEFAULT '',"
                                + "resource_type TEXT NOT NULL,"
                                + "requested REAL NOT NULL DEFAULT 0,"
                                + "granted REAL NOT NULL DEFAULT 0,"
                                + "unit TEXT NOT NULL DEFAULT '',"
                                + "state TEXT NOT NULL DEFAULT 'ACTIVE',"
                                + "lease_expires_at TEXT,"
                                + "created_at TEXT NOT NULL,"
                                + "released_at TEXT,"
                                + "details TEXT NOT NULL DEFAULT '')");
                        s.execute("CREATE INDEX idx_eto_leases_workflow ON eto_resource_leases(workflow_id, state)");
                        s.execute("CREATE TABLE eto_acceptance("
                                + "id TEXT NOT NULL,"
                                + "workflow_id TEXT NOT NULL REFERENCES eto_workflows(id) ON DELETE CASCADE,"
                                + "requirement_id TEXT NOT NULL DEFAULT '',"
                                + "criterion TEXT NOT NULL,"
                                + "mandatory INTEGER NOT NULL DEFAULT 1,"
                                + "status TEXT NOT NULL DEFAULT 'PENDING',"
                                + "evidence TEXT NOT NULL DEFAULT '',"
                                + "verified_at TEXT,"
                                + "PRIMARY KEY(workflow_id, id))");
                        s.execute("CREATE INDEX idx_eto_acceptance_workflow ON eto_acceptance(workflow_id)");
                        s.execute("CREATE TABLE eto_events("
                                + "id TEXT PRIMARY KEY,"
                                + "workflow_id TEXT NOT NULL REFERENCES eto_workflows(id) ON DELETE CASCADE,"
                                + "type TEXT NOT NULL,"
                                + "data_json TEXT NOT NULL DEFAULT '{}',"
                                + "created_at TEXT NOT NULL)");
                        s.execute("CREATE INDEX idx_eto_events_workflow ON eto_events(workflow_id, created_at)");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 18;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Unified adaptive intelligence artifacts and scoped experience/candidate
                    // metadata. Forward-only, additive; existing rows receive safe defaults.
                    try (Statement s = connection.createStatement()) {
                        s.execute("CREATE TABLE intent_specs("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL,"
                                + "task TEXT NOT NULL DEFAULT '',"
                                + "objective TEXT NOT NULL DEFAULT '',"
                                + "expected_outcome TEXT NOT NULL DEFAULT '',"
                                + "task_class TEXT NOT NULL DEFAULT 'GENERIC',"
                                + "complexity INTEGER NOT NULL DEFAULT 1,"
                                + "ambiguity REAL NOT NULL DEFAULT 0,"
                                + "confidence REAL NOT NULL DEFAULT 0.5,"
                                + "status TEXT NOT NULL DEFAULT 'ANALYZED',"
                                + "requirements_json TEXT NOT NULL DEFAULT '[]',"
                                + "assumptions_json TEXT NOT NULL DEFAULT '[]',"
                                + "open_questions_json TEXT NOT NULL DEFAULT '[]',"
                                + "provenance TEXT NOT NULL DEFAULT 'DETERMINISTIC_ANALYSIS',"
                                + "created_at INTEGER NOT NULL,"
                                + "updated_at INTEGER NOT NULL)");
                        s.execute("CREATE INDEX idx_intent_specs_session ON intent_specs(session_id, updated_at)");
                        s.execute("CREATE TABLE strategy_decisions("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL,"
                                + "strategy TEXT NOT NULL,"
                                + "task_class TEXT NOT NULL DEFAULT 'GENERIC',"
                                + "complexity INTEGER NOT NULL DEFAULT 1,"
                                + "ambiguity REAL NOT NULL DEFAULT 0,"
                                + "evolution_pressure INTEGER NOT NULL DEFAULT 0,"
                                + "opportunity_score REAL NOT NULL DEFAULT 0,"
                                + "reason TEXT NOT NULL DEFAULT '',"
                                + "plan_summary TEXT NOT NULL DEFAULT '',"
                                + "created_at INTEGER NOT NULL)");
                        s.execute("CREATE INDEX idx_strategy_decisions_session ON strategy_decisions(session_id, created_at)");
                        s.execute("CREATE TABLE evolution_opportunities("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL,"
                                + "score REAL NOT NULL DEFAULT 0,"
                                + "uncertainty REAL NOT NULL DEFAULT 0,"
                                + "alternative_count INTEGER NOT NULL DEFAULT 0,"
                                + "expected_improvement REAL NOT NULL DEFAULT 0,"
                                + "experiment_cost REAL NOT NULL DEFAULT 0,"
                                + "measurability REAL NOT NULL DEFAULT 0,"
                                + "wrong_choice_risk REAL NOT NULL DEFAULT 0,"
                                + "resources_available REAL NOT NULL DEFAULT 0,"
                                + "historical_evidence REAL NOT NULL DEFAULT 0,"
                                + "reasons_json TEXT NOT NULL DEFAULT '[]',"
                                + "created_at INTEGER NOT NULL)");
                        s.execute("CREATE INDEX idx_opportunities_session ON evolution_opportunities(session_id, created_at)");
                        s.execute("CREATE TABLE exploration_budgets("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL,"
                                + "evolution_pressure INTEGER NOT NULL DEFAULT 0,"
                                + "max_candidates INTEGER NOT NULL DEFAULT 0,"
                                + "max_generations INTEGER NOT NULL DEFAULT 0,"
                                + "max_parallel_agents INTEGER NOT NULL DEFAULT 1,"
                                + "max_model_requests INTEGER NOT NULL DEFAULT 0,"
                                + "max_tokens INTEGER NOT NULL DEFAULT 0,"
                                + "max_elapsed_seconds INTEGER NOT NULL DEFAULT 0,"
                                + "max_cpu_percent REAL NOT NULL DEFAULT 100,"
                                + "max_gpu_memory_mb REAL NOT NULL DEFAULT 0,"
                                + "max_host_memory_mb REAL NOT NULL DEFAULT 0,"
                                + "used_candidates INTEGER NOT NULL DEFAULT 0,"
                                + "used_generations INTEGER NOT NULL DEFAULT 0,"
                                + "used_parallel_agents INTEGER NOT NULL DEFAULT 0,"
                                + "used_model_requests INTEGER NOT NULL DEFAULT 0,"
                                + "used_tokens INTEGER NOT NULL DEFAULT 0,"
                                + "used_elapsed_seconds INTEGER NOT NULL DEFAULT 0,"
                                + "status TEXT NOT NULL DEFAULT 'INACTIVE',"
                                + "stop_reason TEXT NOT NULL DEFAULT '',"
                                + "created_at INTEGER NOT NULL,"
                                + "updated_at INTEGER NOT NULL)");
                        s.execute("CREATE INDEX idx_budgets_session ON exploration_budgets(session_id, updated_at)");
                        s.execute("CREATE TABLE progress_snapshots("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL,"
                                + "sequence INTEGER NOT NULL DEFAULT 0,"
                                + "workspace_fingerprint TEXT NOT NULL DEFAULT '',"
                                + "build_status TEXT NOT NULL DEFAULT 'UNKNOWN',"
                                + "test_status TEXT NOT NULL DEFAULT 'UNKNOWN',"
                                + "evaluation_verdict TEXT NOT NULL DEFAULT '',"
                                + "findings_hash TEXT NOT NULL DEFAULT '',"
                                + "plan_revision INTEGER NOT NULL DEFAULT 0,"
                                + "signals_json TEXT NOT NULL DEFAULT '[]',"
                                + "no_progress_count INTEGER NOT NULL DEFAULT 0,"
                                + "action TEXT NOT NULL DEFAULT 'CONTINUE',"
                                + "rationale TEXT NOT NULL DEFAULT '',"
                                + "created_at INTEGER NOT NULL)");
                        s.execute("CREATE INDEX idx_progress_session ON progress_snapshots(session_id, sequence)");
                        s.execute("CREATE TABLE reasoning_hypotheses("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL,"
                                + "statement TEXT NOT NULL,"
                                + "predictions TEXT NOT NULL DEFAULT '',"
                                + "status TEXT NOT NULL DEFAULT 'PROPOSED',"
                                + "confidence REAL NOT NULL DEFAULT 0.5,"
                                + "evidence TEXT NOT NULL DEFAULT '',"
                                + "parent_id TEXT NOT NULL DEFAULT '',"
                                + "created_at INTEGER NOT NULL,"
                                + "updated_at INTEGER NOT NULL)");
                        s.execute("CREATE INDEX idx_hypotheses_session ON reasoning_hypotheses(session_id, updated_at)");
                        s.execute("CREATE TABLE context_snapshots("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL,"
                                + "agent_run_id TEXT NOT NULL DEFAULT '',"
                                + "scope TEXT NOT NULL DEFAULT 'session',"
                                + "estimated_tokens INTEGER NOT NULL DEFAULT 0,"
                                + "dropped_messages INTEGER NOT NULL DEFAULT 0,"
                                + "truncated_messages INTEGER NOT NULL DEFAULT 0,"
                                + "source_summaries_json TEXT NOT NULL DEFAULT '[]',"
                                + "conflicts_json TEXT NOT NULL DEFAULT '[]',"
                                + "stale_items_json TEXT NOT NULL DEFAULT '[]',"
                                + "created_at INTEGER NOT NULL)");
                        s.execute("CREATE INDEX idx_context_snapshots_session ON context_snapshots(session_id, created_at)");
                        s.execute("CREATE TABLE plan_revisions("
                                + "id TEXT PRIMARY KEY,"
                                + "session_id TEXT NOT NULL,"
                                + "workflow_id TEXT NOT NULL DEFAULT '',"
                                + "revision INTEGER NOT NULL DEFAULT 1,"
                                + "reason TEXT NOT NULL DEFAULT 'INITIAL',"
                                + "preserved_task_ids_json TEXT NOT NULL DEFAULT '[]',"
                                + "task_ids_json TEXT NOT NULL DEFAULT '[]',"
                                + "plan_json TEXT NOT NULL DEFAULT '{}',"
                                + "created_at INTEGER NOT NULL)");
                        s.execute("CREATE INDEX idx_plan_revisions_session ON plan_revisions(session_id, revision)");
                        s.execute("ALTER TABLE experiences ADD COLUMN scope TEXT NOT NULL DEFAULT 'GLOBAL'");
                        s.execute("ALTER TABLE experiences ADD COLUMN workspace_id TEXT NOT NULL DEFAULT ''");
                        s.execute("ALTER TABLE experiences ADD COLUMN task_class TEXT NOT NULL DEFAULT ''");
                        s.execute("ALTER TABLE experiences ADD COLUMN conditions TEXT NOT NULL DEFAULT ''");
                        s.execute("ALTER TABLE experiences ADD COLUMN status TEXT NOT NULL DEFAULT 'ACTIVE'");
                        s.execute("ALTER TABLE experiences ADD COLUMN supersedes_id TEXT NOT NULL DEFAULT ''");
                        s.execute("ALTER TABLE experiences ADD COLUMN evidence_hash TEXT NOT NULL DEFAULT ''");
                        s.execute("ALTER TABLE experiences ADD COLUMN retrieval_count INTEGER NOT NULL DEFAULT 0");
                        s.execute("ALTER TABLE experiences ADD COLUMN last_used_at TEXT");
                        s.execute("ALTER TABLE candidates ADD COLUMN genome_json TEXT NOT NULL DEFAULT '{}'");
                        s.execute("ALTER TABLE candidates ADD COLUMN parent_candidate_ids_json TEXT NOT NULL DEFAULT '[]'");
                        s.execute("ALTER TABLE candidates ADD COLUMN generation INTEGER NOT NULL DEFAULT 0");
                        s.execute("ALTER TABLE candidates ADD COLUMN experiment_config_json TEXT NOT NULL DEFAULT '{}'");
                        s.execute("ALTER TABLE candidates ADD COLUMN resource_consumption_json TEXT NOT NULL DEFAULT '{}'");
                        s.execute("ALTER TABLE candidates ADD COLUMN fitness_json TEXT NOT NULL DEFAULT '{}'");
                        s.execute("ALTER TABLE candidates ADD COLUMN acceptance_status TEXT NOT NULL DEFAULT 'UNKNOWN'");
                        s.execute("ALTER TABLE candidates ADD COLUMN lineage_history_json TEXT NOT NULL DEFAULT '[]'");
                    }
                }
            },
            new Migration() {
                @Override
                public int version() {
                    return 19;
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    // Actual measured token breakdown for exploration budgets. Additive;
                    // existing V18 rows receive zero defaults.
                    try (Statement s = connection.createStatement()) {
                        s.execute("ALTER TABLE exploration_budgets ADD COLUMN used_prompt_tokens INTEGER NOT NULL DEFAULT 0");
                        s.execute("ALTER TABLE exploration_budgets ADD COLUMN used_completion_tokens INTEGER NOT NULL DEFAULT 0");
                        s.execute("ALTER TABLE exploration_budgets ADD COLUMN used_reasoning_tokens INTEGER NOT NULL DEFAULT 0");
                    }
                }
            });
}
