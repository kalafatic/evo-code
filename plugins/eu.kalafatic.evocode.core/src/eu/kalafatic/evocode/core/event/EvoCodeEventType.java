package eu.kalafatic.evocode.core.event;

/** Typed event types published on the EVO-Code event bus. */
public enum EvoCodeEventType {

    // Session lifecycle
    SESSION_CREATED,
    SESSION_STATE_CHANGED,
    SESSION_RENAMED,
    SESSION_DELETED,
    ENGINEERING_OUTCOME_RECORDED,
    ENGINEERING_WORKFLOW_COMPLETED,
    SESSION_METADATA_UPDATED,
    MESSAGE_APPENDED,

    /** Incremental streaming tokens of an in-progress assistant message (dataJson:
     *  {"content":"<delta>"}). The definitive message arrives via MESSAGE_APPENDED. */
    MESSAGE_PARTIAL,

    // Execution
    AGENT_RUN_STARTED,
    AGENT_RUN_COMPLETED,
    TOOL_CALL_STARTED,
    TOOL_CALL_COMPLETED,
    EXECUTION_PROGRESS,

    // Workspace / repositories
    WORKSPACE_CREATED,
    WORKSPACE_RENAMED,
    WORKSPACE_DELETED,
    REPOSITORY_ADDED,
    REPOSITORY_REMOVED,
    REPOSITORY_CHANGED,

    // Build / test
    BUILD_COMPLETED,

    // Multi-agent delegation
    DELEGATION_STARTED,
    DELEGATION_COMPLETED,
    DELEGATION_CONFLICT,

    // Process intelligence (strategy / decision / process evolution)
    PROCESS_UPDATED,
    STRATEGY_SELECTED,
    STRATEGY_REJECTED,
    STRATEGY_SWITCHED,
    DECISION_RECORDED,
    EVALUATION_COMPLETED,
    HANDOFF_RECORDED,

    // Memory / experience
    EXPERIENCE_RECORDED,
    EXPERIENCE_RETRIEVED,

    // Model / provider intelligence
    MODEL_PERFORMANCE_RECORDED,
    MODEL_USAGE_RECORDED,
    PROVIDER_SUBSTITUTED,

    // Durable resume / crash recovery
    SESSION_RESUME_QUEUED,
    SESSION_RESUMED,

    // Evolutionary candidates
    CANDIDATE_CREATED,
    CANDIDATE_EVALUATED,
    CANDIDATE_SELECTED,
    CANDIDATE_INTEGRATED,
    CANDIDATE_INTEGRATION_FAILED,

    // Interactive intervention
    INTERVENTION_RECEIVED,
    INTERVENTION_DECIDED,

    // Engineering Task Orchestration (ETO)
    ETO_WORKFLOW_CREATED,
    ETO_STAGE_TRANSITION,
    ETO_CLARIFICATION_REQUIRED,
    ETO_CLARIFICATION_ANSWERED,
    ETO_RESOURCE_ALLOCATED,
    ETO_RESOURCE_RELEASED,
    ETO_TASK_STARTED,
    ETO_TASK_COMPLETED,
    ETO_VERIFICATION_RESULT,
    ETO_FAILURE,
    ETO_RECOVERY,
    ETO_ACCEPTANCE,
    ETO_DELIVERY,

    // System
    SYSTEM_INFO,
    SYSTEM_ERROR
}
