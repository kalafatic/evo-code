# Phase-3 Agent Orchestration Remediation Report

Generated: 2026-12-21 (workspace session)  
Repository: `/home/petr/git/evo-code-221126`  
Baseline preserved untouched: `/tmp/evo-llm-benchmark/harness-comparison-20261221`  
Phase-3 evidence root: `/tmp/evo-llm-benchmark/phase3`

## 1. Executive summary

The Phase-2 EVO-Code orchestration failure was reproduced and fixed at its root cause:
`EvoCodeApi.executeTool` held the per-session mutation lock across tool execution, including
`delegate_task` child execution, while the child agent appended messages to the same SQLite
session and blocked on the same monitor. The session lock is now held only around the
state-transition phase; tool/model/child execution runs outside it. Durable delegation
persistence was also fixed (insert once, update subsequent RUNNING/COMPLETED/FAILED states
with the owning agent run id; terminal states only stamp `completed_at`).

A second harness gap was found during the Phase-3 benchmark and fixed: Tycho/Eclipse-layout
modules (`pom.xml` with sources directly under `src/`) were reported with zero source
directories after metadata isolation. Maven-layout and `src/` fallback discovery now both
work without writing `.classpath`, `.settings/`, `.project` or `bin/` into repositories.

All Java changes were verified with Java 25 Maven/Tycho (`mvn -B verify`, see §6).

## 2. Root-cause analysis

### 2.1 Parent/child session-lock deadlock
- `plugins/eu.kalafatic.evocode.server/.../EvoCodeApi.java`: `executeTool` wrapped the whole
  tool invocation in `sessions.withSessionLock(sessionId, ...)`. For `delegate_task` that
  lock remained held while `MultiAgentRuntime.run` waited for its child.
- The child `ToolCallingAgentLoop` writes assistant/tool messages through
  `SqliteSessionService.appendMessage`, which synchronizes on the same per-session monitor
  (`SqliteSessionService.java` lock map). The child thread therefore entered `BLOCKED`;
  the child never completed; the parent HTTP request timed out and the session remained
  unusable for same-session mutations.
- Evidence: `/tmp/evo-llm-benchmark/phase3/repro/jstack_*.txt`, `/tmp/evo-llm-benchmark/phase3/repro/repro_result.json`,
  `/tmp/evo-llm-benchmark/phase3/repro/repro2_result.json`.

### 2.2 Delegation records stuck at QUEUED
- `MultiAgentRuntime.persist` called `DelegationService.record` for every state update.
- `SqliteDelegationService.record` always executed `INSERT INTO delegations`; duplicate
  primary-key exceptions were swallowed, so RUNNING/COMPLETED/FAILED transitions never
  persisted (and `agent_run_id` was never stored). Delegation recovery could not reconcile
  an in-flight delegation against its run.
- Fixed with insert-once/update-subsequent persistence, an explicit
  `DelegationService.update(..., agentRunId)` overload and terminal-state-aware
  `completed_at`.

### 2.3 Other Phase-3 defects addressed
- `DelegateTaskTool` rejected models that serialized the `tasks` array as a JSON string;
  it now parses a bounded JSON-array string into tasks (observed in Qwen3-14B Task G).
- Read-only roles needed both policy and OS isolation enforced: TESTER/REVIEWER/ARCHITECT
  are rejected for mutating file tools and shell/build/test processes run under Landlock
  with a read-only workspace (writable private temp only).
- Reasoning control was added through the existing runtime registration/configuration and
  `LlmProvider` adapter contract (Ollama `think`, OpenAI-compatible `reasoning_effort`,
  ENR `reasoning`/`reasoningEffort`), with effective setting recorded in
  `MODEL_USAGE_RECORDED` diagnostics.
- Tool-loop detection was added in `ToolCallingAgentLoop` with configurable thresholds and
  per-task budgets; one recovery warning is injected before a clear termination reason.

## 3. Lifecycle and continuation semantics

- Delegation lifecycle: `QUEUED -> RUNNING -> COMPLETED | FAILED | CANCELLED | BLOCKED`.
  Startup recovery maps orphaned in-flight `QUEUED`/`RUNNING` delegations to `INTERRUPTED`
  (or to the persisted run's terminal state) and never treats `QUEUED` as success.
- Duplicate delegation is prevented: an active duplicate key returns a structured failure,
  and a completed delegation of the same parent/role/task is reused without re-execution.
- Parent execution waits for real child completion; timeouts (default 600s, configurable
  via `MultiAgentRuntime.setChildTimeoutSeconds`) cancel the child future, finish its agent
  run as failed and propagate a structured timeout failure.
- Session continuation (`SessionExecutor`):
  - `CREATED`/`SUSPENDED`/`WAITING_FOR_APPROVAL` -> validated transition to `RUNNING`;
  - stale/interrupted `RUNNING` without an active worker -> explicit recovery through
    `RUNNING -> SUSPENDED -> RUNNING` with a diagnostic message;
  - `COMPLETED`/`FAILED`/`CANCELLED` -> explicit continuation/retry to `RUNNING` with a
    recorded system message (state machine updated and tested);
  - active execution, `ARCHIVED` or unsupported states are rejected explicitly.

## 4. Before / after / OpenCode benchmark tables

Preserved Phase-2 baseline: `/tmp/evo-llm-benchmark/harness-comparison-20261221`. Phase-3 raw after-fix results:
`/tmp/evo-llm-benchmark/phase3/benchmark/raw/evo-code`; baseline raw before: `/tmp/evo-llm-benchmark/harness-comparison-20261221/raw/evo-code`; OpenCode
baseline raw: `/tmp/evo-llm-benchmark/harness-comparison-20261221/raw/opencode`.

### 4.1 EVO-Code BEFORE (Phase-2 baseline)

| Model | Task | Status | Eval PASS | State | Duration s | Tools | Delegation roles |
|---|---|---|---:|---|---:|---:|---|
| Qwen3-14B | C | NOT_TESTED | NO | - | - | - | - |
| Qwen3-14B | F | TIMEOUT | NO | RUNNING | 300.322 | 13 | - |
| Qwen3-14B | G | NOT_TESTED | NO | - | - | - | - |
| Qwen3-Coder-30B-32K | C | PARTIAL | NO | - | 133.132 | 2 | - |
| Qwen3-Coder-30B-32K | F | NOT_TESTED | NO | - | - | - | - |
| Qwen3-Coder-30B-32K | G | NOT_TESTED | NO | - | - | - | - |
| MiMo-Bench-16K | C | FAIL | NO | - | 111.76 | - | - |
| MiMo-Bench-16K | F | NOT_TESTED | NO | - | - | - | - |
| MiMo-Bench-16K | G | NOT_TESTED | NO | - | - | - | - |

### 4.2 EVO-Code AFTER (Phase-3, rebuilt product, isolated instances, reasoning disabled for thinking-capable models)

| Model | Task | Status | Eval PASS | State | Duration s | Tools | Delegation roles |
|---|---|---|---:|---|---:|---:|---|
| Qwen3-14B | C | TIMEOUT | NO | RUNNING | 240.144 | 10 | - |
| Qwen3-14B | F | TIMEOUT | YES | RUNNING | 241.03 | 8 | - |
| Qwen3-14B | G | TIMEOUT | NO | RUNNING | 420.929 | 18 | BUILD |
| Qwen3-Coder-30B-32K | C | PARTIAL | NO | WAITING_FOR_APPROVAL | 193.562 | 30 | - |
| Qwen3-Coder-30B-32K | F | PARTIAL | NO | FAILED | 161.355 | 40 | - |
| Qwen3-Coder-30B-32K | G | TIMEOUT | NO | RUNNING | 420.939 | 45 | BUILD |
| MiMo-Bench-16K | C | PARTIAL | NO | FAILED | 123.939 | 42 | - |
| MiMo-Bench-16K | F | PARTIAL | NO | FAILED | 25.223 | 30 | - |
| MiMo-Bench-16K | G | NOT_TESTED | NO | - | - | - | - |

### 4.3 OpenCode baseline (unchanged, preserved)

| Model | Task | Status | Eval PASS | State | Duration s | Tools | Delegation roles |
|---|---|---|---:|---|---:|---:|---|
| Qwen3-14B | C | TIMEOUT | NO | - | 241.033 | 8 | - |
| Qwen3-14B | F | PASS | YES | - | 211.877 | 5 | - |
| Qwen3-14B | G | NOT_TESTED | NO | - | - | - | - |
| Qwen3-Coder-30B-32K | C | NOT_TESTED | NO | - | - | - | - |
| Qwen3-Coder-30B-32K | F | NOT_TESTED | NO | - | - | - | - |
| Qwen3-Coder-30B-32K | G | NOT_TESTED | NO | - | - | - | - |
| MiMo-Bench-16K | C | NOT_TESTED | NO | - | - | - | - |
| MiMo-Bench-16K | F | TIMEOUT | NO | - | 181.009 | 38 | - |
| MiMo-Bench-16K | G | NOT_TESTED | NO | - | - | - | - |

Notes:
- Only model/task combinations actually present in baseline raw and Phase-3 raw are shown;
  `NOT_TESTED` means no raw evidence exists and is never scored as PASS.
- Qwen3-14B Task F Phase-3 independent review evaluation was PASS (`seeded_defects_score=4/4`,
  `no_source_or_test_modified=true`, `read_only_ok=true`) in the final run; the session was
  still running at the 240s deadline, so its runtime classification is TIMEOUT even though
  the independent evaluation passed. An earlier run completed in 156s with independent
  PASS (3/4 defects) before the final JDT layout fix (log:
  `/tmp/evo-llm-benchmark/phase3/traces/run_evo_qwen3_14b_F.log`).
- MiMo F terminated in 25s with `Tool loop detected: run_tests repeated 3 equivalent times
  without progress` instead of the baseline 181s repeated-call timeout.
- Task G full role chain did not pass with local models; delegation execution and
  read-only parent/child behavior are evidenced by raw delegations/tool traces and the
  deterministic `OrchestrationWorkflowTest`.

## 5. Direct after-fix product probes

Source: `/tmp/evo-llm-benchmark/phase3/after/after_fix_probes.json`

- Direct `delegate_task`: ok=True, wall=4.6882s,
  child summary=`PHASE3_CHILD_OK`,
  durable delegation state=`COMPLETED`,
  same-session follow-up read=`True`.
- Session continuation: turn1=`COMPLETED`,
  second start accepted=`True`
  in `0.039s`,
  turn2=`COMPLETED`,
  explicit continuation message=`True`.
- Read-only REVIEWER: `write_file` error=`Tool 'write_file' mutates state and is blocked for read-only agent roles (TESTER/REVIEWER/ARCHITECT)`;
  shell output=`/bin/bash: line 1: shell_forbidden.txt: Permission denied
PHASE3_AFTER_TOKEN_445566
`;
  forbidden files exist=`False/False`.
- Reasoning diagnostics: effective setting observed in usage events =
  `['disabled']`.

## 6. Test results and verification

Full Java 25 Maven/Tycho verification:
`JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 mvn -B verify` -> **BUILD SUCCESS**;
Tests run: 424, Failures: 0, Errors: 0, Skipped: 3
(`DeepSeekLiveSmokeTest`, `EnrLiveIntegrationTest`, `LiveOllamaTest` skipped by environment
assumptions/disabling live flags); log: `/tmp/evo-llm-benchmark/phase3/traces/final_mvn_verify.log`. Focused new/regression test classes:

- `DelegationHttpLockTest` (lock release + completed durable record + stringified tasks)
- `DelegationRuntimeRegressionTest` (failure/timeout propagation, duplicate prevention,
  parent waits for real child write, TESTER/REVIEWER read-only blocking)
- `OrchestrationWorkflowTest` (ARCHITECT -> BUILD -> TESTER -> REVIEWER -> ARCHITECT)
- `ToolLoopDetectionTest` (repeated equivalent calls warning/termination, legitimate
  different-argument repetition, tool-call budget, explicit disable)
- `SessionContinuationTest` (new/completed/suspended/interrupted/retry/active/archived)
- `ReasoningConfigTest` (Ollama/OpenAI/ENR wire parameters, factory config propagation,
  effective parsing; `ContextBudgetTest` asserts `reasoningSetting` diagnostics)
- `JavaWorkspaceMetadataIsolationTest` (no `.classpath`/`.settings`/`bin`/`.project`
  metadata in repositories; Tycho `pom.xml` + `src/` layout discovery)
- `ExecutionServiceTest` / `ToolEngineTest` (OS Landlock read-only workspace isolation;
  mutating tools blocked for read-only roles)

## 7. Changed files (production)

See the final implementation report in the repository root for the exact complete list.
Key production files:
- `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeApi.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/agent/MultiAgentRuntime.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/execution/SessionExecutor.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/orchestration/ToolCallingAgentLoop.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tools/DelegateTaskTool.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tool/{Tool,ToolContext,ToolEngine}.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/process/{ExecutionService,ProcessSandbox}.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tools/{ShellTool,BuildTool,TestTool,WriteFileTool,EditFileTool}.java`
- `plugins/eu.kalafatic.evocode.core/src/eu/kalafatic/evocode/core/model/{AgentRole,SessionState}.java`
- `plugins/eu.kalafatic.evocode.core/src/eu/kalafatic/evocode/core/service/DelegationService.java`
- `plugins/eu.kalafatic.evocode.persistence/src/eu/kalafatic/evocode/persistence/service/SqliteDelegationService.java`
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/{ReasoningConfig,OllamaProvider,OpenAiCompatibleProvider,EnrProvider}.java`
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/runtime/RuntimeAdapterFactory.java`
- `plugins/eu.kalafatic.evocode.java.tooling/src/eu/kalafatic/evocode/java/tooling/jdt/JavaWorkspaceManager.java`

## 8. Limitations

- Full `ARCHITECT -> BUILD -> TESTER -> REVIEWER -> ARCHITECT` LLM orchestration did not
  complete with the local models within the benchmark budgets; both Qwen3-14B and
  Qwen3-Coder-30B-32K hit task timeouts while delegating/child work was in progress.
  The deterministic integration test and direct API probes prove the orchestration path.
- Qwen3-14B Task F final run passed independent review criteria but exceeded the 240s
  task deadline by ~1s; an earlier run completed within 156s with independent PASS.
- Qwen3-14B Task C introduced a duplicate `isSpecialToken` method (model error); MiMo
  Task C exhausted the iteration budget; Qwen3-Coder Task C only compiled class files
  and did not modify source. These are model/harness limitations, not pass results.
- The production service on port 48080 was deliberately not restarted/replaced; all
  benchmark and verification used isolated product instances with isolated home/DB/ports.
- Only selected priority tasks were run within local inference cost; untested combinations
  are marked NOT_TESTED.
