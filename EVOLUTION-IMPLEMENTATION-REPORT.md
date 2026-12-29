# EVO-Code — Evolutionary Engineering Organization: Implementation Report

Continues from the verified baseline (266 tests green) and the read-only audit in
`EVOLUTION-ARCHITECTURE-AUDIT.md`. This report covers the implemented evolutionary
candidate layer and the preceding correctness/validation work.

---

## 1. What was implemented

### Increment 3/4 — Candidate isolation + evolutionary execution (the missing core)
- **`Candidate`** (core model): id, sessionId, processId, `round`, `parentCandidateId`,
  `strategyId`, title, approach, `worktreeRoot`, `state`, evaluation, timestamps.
  States: `PROPOSED/IMPLEMENTING/IMPLEMENTED/EVALUATED/SELECTED/REJECTED/INTEGRATED`.
- **`CandidateService`** (core) + **`SqliteCandidateService`** (persistence) + migration
  **V13** (`candidates` table + index). Registered in `PersistenceActivator`.
- **`CandidateIsolation`** (harness `evolution`): copies the shared baseline (excluding
  `.git`) into a candidate-specific directory, `git init` + commit. Each candidate gets an
  independent source state; no cross-candidate contamination; recoverable from
  `worktreeRoot`.
- **`EvolutionEngine`** (harness `evolution`): one evolution round develops N independent
  candidates (bounded by `maxCandidates`), runs each implementer against its isolated
  workspace via the existing `ToolCallingAgentLoop`, collects its changes, independently
  evaluates each via `EvaluationEngine`, persists candidates with lineage, and selects the
  strongest valid candidate (mandatory `PASS`/`PASS_WITH_LIMITATIONS` gate), rejecting the
  rest. It is a coordinator over existing primitives — not a second execution engine.
- Exported `eu.kalafatic.evocode.harness.evolution`.

### Prior increments retained (already verified)
Multi-agent runtime + during-execution conflict enforcement + controlled integration
(`SubagentResultIntegrator`); delegation recovery (`DelegationRecoveryService` +
`agentRunId`, migration V11); adaptive routing (`AdaptiveModelSelector` verdict weighting +
`MODEL_SELECTED` decision); experience provenance + confidence + feedback (migrations
V10/V12); SSE `Last-Event-ID` reconnection; crash/resume.

---

## 2. Database migrations (cumulative V1–V13)
- V5 `build_results.repository_id` · V6 `handoffs` · V7 `delegations` · V8 `experiences` ·
  V9 `model_performance` · V10 `experiences.confidence` · V11 `delegations.agent_run_id` ·
  V12 `experiences.provenance` · V13 `candidates`.
- All additive; `PersistenceRoundTripTest` asserts idempotent versioned migration (now 13).

---

## 3. Test and verification results

Authoritative build: `mvn -B clean verify` (Java 25, Tycho 5.0.4).

**`Tests run: 267, Failures: 0, Errors: 0, Skipped: 1`**
(skip = opt-in `LiveOllamaTest.completesChatAgainstLiveOllama`).

- **Evolutionary execution**: `EvolutionEngineTest` — two candidates in isolated dirs,
  distinct source states, independent evaluation, one `SELECTED` (PASS) and one `REJECTED`
  (FAIL).
- **Delegation recovery**: `DelegationRecoveryTest`.
- **Multi-agent correctness**: `MultiAgentRuntimeTest`, `ParallelDelegationTest`,
  `SubagentIntegrationTest`.
- **Strategy/experience/adaptive**: `StrategyEvolutionTest`, `StrategyProposerTest`,
  `ExperienceReuseTest`, `ExperienceFeedbackTest`, `ExperienceProvenanceTest`,
  `ExperienceRetrieverTest`, `AdaptiveModelSelectorTest`, `AdaptiveRoutingTest`.
- **Recovery/events**: `CrashRecoveryTest`, `ResumeTest`, `ProcessEventsReplayTest`,
  `SseReconnectionTest`.
- **Real LLM**: `RealModelEndToEndTest` (passed against local `llama3.2:3b`).

---

## 4. Remaining gaps (honest)

- **Interactive intervention lifecycle** (Increment 2): not yet implemented — no
  `Intervention` entity, classification, revision binding, or targeted replanning.
- **Evolution parallelism**: candidates currently execute sequentially; parallel candidate
  execution with a concurrency bound is a follow-up.
- **Evolution learning** (Increment 5): candidate evaluation outcomes are not yet written
  back into `ExperienceMemory` (winner/failed-approach reuse).
- **TEIP evolution/intervention contracts** (Increment 6): no new TEIP schemas; existing
  API/SSE/replay boundaries remain the integration surface.
- **Stale-diff / stale-version write rejection** at the file-write level: not implemented
  (ChangeSet versioning provides lineage, not write-time conflict rejection).
- **Real-model multi-scenario suite**: limited to a trivial single-turn task; multi-step
  tool-protocol scenarios are reliability-limited on the available small local model.

---

## 5. Definition-of-done status

Demonstrated end-to-end: a task is decomposed into **independent candidate solutions**
(isolated environments), each independently evaluated, a **valid winner selected** with
rejected candidates retained, all with durable lineage, evidence, and recovery — layered on
the existing multi-agent, strategy, experience, adaptive-routing, and independent-evaluation
machinery over one shared core. The intervention lifecycle and TEIP evolution contracts are
the remaining documented increments.

No commits or pushes were performed.
