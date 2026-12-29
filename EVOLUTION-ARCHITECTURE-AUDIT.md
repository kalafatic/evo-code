# EVO-Code — Autonomous Evolutionary Engineering Organization
## Architecture Audit, Target Architecture & Decision Record

Status: read-only audit + validated target. Implementation follows in
`EVOLUTION-IMPLEMENTATION-REPORT.md`.

---

## 1. Audit classification (verified against current source, tests, and runtime)

Legend: **IV** = implemented & verified · **IPV** = implemented, insufficiently verified ·
**PART** = partially implemented · **MISSING** = absent · **INC** = architecturally
inconsistent · **BROKEN** = defective.

| Capability | Class | Components | Evidence |
|---|---|---|---|
| Session lifecycle | IV | `Session`, `SessionState`, `SqliteSessionService`, `SessionRecoveryService` | `SessionStateMachineTest`, `SessionLifecycleManagementTest`, `EventsRecoveryAndSecretsTest` |
| OS-process authority | IV | `ExecutionService` (single) | `ExecutionServiceTest` (6) |
| Agent lifecycle | IV | `AgentEngine`, `AgentRun`, `ExecutionAuditService` | `ExecutionAuditPersistenceTest` |
| Dynamic parallel delegation | IV | `MultiAgentRuntime`, `DelegateTaskTool`, `DelegationService` | `MultiAgentRuntimeTest` (4), `ParallelDelegationTest` (2) |
| Controlled subagent integration | IV | `SubagentResultIntegrator` | `SubagentIntegrationTest` (3) |
| Delegation recovery | IV | `DelegationRecoveryService` (+`agentRunId`) | `DelegationRecoveryTest` |
| Strategy generation/selection | IV | `StrategyPlanner`, `StrategyProposer`, `ModelStrategyProposer` | `StrategyEvolutionTest` (2), `StrategyProposerTest` |
| Experience memory | IV | `ExperienceService`, `ExperienceMemory`, `ExperienceRetriever` (lexical + embedding), confidence + provenance | `ExperienceReuseTest`, `ExperienceFeedbackTest`, `ExperienceRetrieverTest` (3), `ExperienceProvenanceTest` |
| Adaptive model routing | IV | `AdaptiveModelSelector`, `ModelPerformanceService` | `AdaptiveModelSelectorTest` (2), `AdaptiveRoutingTest` |
| Provider substitution | IV | `SessionExecutor.ensureUsable/findSubstitute` | `ModelSubstitutionTest` |
| Independent evaluation | IV | `EvaluationEngine`, `VerificationService`, `BuildResultService` | `EvolutionEvaluationTest`, `InconclusiveCompletionTest`, `BuildEvidenceTest` |
| Durable events + replay + SSE | IV | `EventLog`, `SseHub` (Last-Event-ID), `EvoCodeApi` | `ProcessEventsReplayTest`, `SseReconnectionTest` |
| Crash/resume | IV | `SessionRecoveryService`, `SessionExecutor.resume`, `HandoffService` | `CrashRecoveryTest`, `ResumeTest` |
| **Candidate (independent solution)** | **MISSING** | — | no `Candidate` entity, no isolation, no round/selection |
| **Candidate isolation** | **MISSING** | — | no per-candidate working environment |
| **Evolution rounds & lineage** | PART (strategy lineage only) | `Strategy.parentStrategyId` | no candidate lineage/round |
| **Candidate comparison & winner selection** | MISSING | — | no multi-candidate selection |
| **Interactive intervention lifecycle** | MISSING | — | no intervention entity/classification/revision binding |
| **TEIP intervention/evolution contracts** | PART | `EvoCodeApi`, `SseHub`, `/events` replay | no intervention or candidate TEIP schemas |

Real-LLM validation: `RealModelEndToEndTest` passes against local `llama3.2:3b` (trivial
single-turn). Deterministic multi-agent/evaluation tests use `FakeLlmProvider`.

---

## 2. Target architecture — three integrated capabilities

### A. Autonomous Engineering Organization
Dynamic role assignment (Director/Architect/Researcher/Planner/Implementer/Reviewer/Critic/
Tester/Integration/Evaluator) as **role assignments over the existing `AgentRole` +
`MultiAgentRuntime`**, not new runtimes. Coordination stays in `SessionExecutor`.

### B. Interactive Engineering Collaboration
A first-class `Intervention` lifecycle bound to the session + ChangeSet/source revision,
classified (COMMENT/SUGGESTION/CHANGE_REQUEST/CORRECTION/REJECTION/ALTERNATIVE_REQUEST/
QUESTION/APPROVAL/PRIORITY_CHANGE/DIRECTION_CHANGE), with targeted replanning.

### C. Evolutionary Engineering
First-class `Candidate` (independent solution) with isolated environment, round, lineage,
independent evaluation, and winner selection.

---

## 3. Concept distinctions (mandatory)

- **Agent** — worker (role, capabilities). → existing `AgentRun`/`AgentEngine`.
- **Strategy** — approach. → existing `Strategy`.
- **Candidate** — independently developed solution. → **new `Candidate`**.
- **ChangeSet** — concrete modifications. → existing `ChangeSet`.
- **Evolution Round** — a generation of candidates. → `Candidate.round`.
- **Lineage** — derivation history. → `Candidate.parentCandidateId` (+ `Strategy.parentStrategyId`).
- **Winner** — selected candidate. → `Candidate.SELECTED`.

---

## 4. Existing-to-target component mapping

| Target responsibility | Decision |
|---|---|
| Session/execution lifecycle | **Reuse** `SessionExecutor` |
| OS process authority | **Reuse** `ExecutionService` |
| Delegation/parallelism | **Reuse** `MultiAgentRuntime` |
| Strategy generation/selection | **Reuse** `StrategyPlanner` |
| Independent evaluation | **Reuse** `EvaluationEngine` |
| Experience/learning | **Reuse** `ExperienceMemory` |
| Model routing | **Reuse** `AdaptiveModelSelector` |
| Persistence/recovery | **Reuse** SQLite + `*RecoveryService` |
| Candidate entity + round + selection | **Introduce** `Candidate`, `CandidateService`, `EvolutionEngine` (no existing equivalent) |
| Candidate isolation | **Introduce** `CandidateIsolation` (plain filesystem copy + fresh git; no existing equivalent) |
| Intervention lifecycle | **Introduce** `Intervention`, `InterventionService` (next increment) |

New components are introduced only where no existing responsibility can be extended.

---

## 5. Architecture Decision Records (ADR)

- **ADR-1** Candidate is a distinct first-class entity (not folded into Strategy or
  ChangeSet): isolation, lineage, round and selection are candidate concerns.
- **ADR-2** Candidate isolation = copy baseline (excluding `.git`) + `git init` + commit, in
  a candidate-specific directory. No unsafe git/worktree manipulation; recoverable from
  `Candidate.worktreeRoot`.
- **ADR-3** EvolutionEngine reuses `ToolCallingAgentLoop` (implementers), `EvaluationEngine`
  (independent evaluation), `ChangeManager` (evidence) and `CandidateService` (persistence) —
  it is a coordinator, not a second execution engine.
- **ADR-4** Winner selection is a mandatory gate: only `PASS`/`PASS_WITH_LIMITATIONS`
  candidates are selectable; no winner is declared otherwise.
- **ADR-5** Evolution is bounded by `maxCandidates`/`maxRounds` (resource control); a
  trivial task does not force candidates.

---

## 6. Architectural validation (resolved)

- Single session lifecycle: yes (`SessionService`/`SessionExecutor`).
- Single process authority: yes (`ExecutionService`).
- No duplicate orchestration runtime: `EvolutionEngine` is a coordinator over existing primitives.
- Agent/Strategy/Candidate/ChangeSet distinct: yes (ADR-1).
- Candidate execution isolated: yes (`CandidateIsolation`, proven by test).
- Candidate evaluation independent: yes (separate `EvaluationEngine` over candidate evidence).
- Intervention revision-aware: pending (Intervention increment).
- Recovery preserves candidate state: `Candidate.worktreeRoot` + `CandidateService` persist
  across restart (selection is durably recorded).
- No second generic Darwin engine: evolution logic is engineering-specific and stays in
  EVO-Code; Evolution's generic Darwin capabilities are not duplicated.
- TEIP/UPM responsibilities remain separate (TEIP = contracts, UPM = platform mechanisms).

---

## 7. Compatibility & migrations

Forward migrations V1–V13 (V13 adds `candidates`). All additive `ALTER`/`CREATE`; no
destructive changes. Existing public APIs preserved. New `CandidateService` and
`EvolutionEngine` are additive.
