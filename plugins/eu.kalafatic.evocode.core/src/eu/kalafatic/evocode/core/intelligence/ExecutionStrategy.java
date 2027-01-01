package eu.kalafatic.evocode.core.intelligence;

/** Execution strategy selected by the unified adaptive harness for one task. */
public enum ExecutionStrategy {
    /** Standard efficient single-agent execution path. */
    DIRECT,
    /** Adaptive planning with sequential/parallel planned tasks. */
    PLANNED,
    /** Planned execution with bounded iteration/replanning. */
    ITERATIVE,
    /** Bounded alternative candidate generation/evaluation (evolutionary exploration). */
    EXPLORATORY,
    /** Recovery/replanning after failure, interruption or contradiction. */
    RECOVERY
}
