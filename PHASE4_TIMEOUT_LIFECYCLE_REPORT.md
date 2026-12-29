# Phase 4 — Timeout, Cancellation and Lifecycle Integrity Report

Date: 2026-12-22

## 1. Implementation changes

### 1.1 Parent/session execution timeout (`SessionExecutor`)
- Added configurable per-run timeout (`setExecutionTimeoutSeconds(long)`; system
  property `evo-code.session.timeoutSeconds`, default 0 = unbounded).
- Timeout scheduling uses identity-checked per-run cancellation token so a completed run
  or later continuation cannot be cancelled by an earlier timer.
- On timeout: cancellation propagates through the existing cancellation supplier to
  active delegation children; agent run is finished `FAILED`; session records durable
  messages `[TIMEOUT] Execution timed out after Ns` and
  `Terminal execution reason: Execution timed out after Ns`; event
  `SYSTEM_ERROR {code:EXECUTION_TIMEOUT}`; session transitions to `FAILED`.
- Explicit cancellation similarly records `[CANCELLED] Execution cancelled` and
  `Terminal execution reason: Execution cancelled`; session transitions to `CANCELLED`.
- Cancellation and timeout are idempotent; cleanup runs in `finally` with
  `cancellations.remove(sessionId, cancelled)`.

### 1.2 Delegation timeout/cancellation/reason propagation (`MultiAgentRuntime`)
- Per-child hard deadline (`setChildTimeoutSeconds`, property
  `evo-code.delegation.childTimeoutSeconds`, default 600s): subtracts from parent wait,
  cancels child future, marks child agent run `FAILED`, persists delegation `FAILED` with
  `"Child delegation timed out after Ns"` and publishes `DELEGATION_COMPLETED` with
  `reason=TIMEOUT` and error.
- Parent cancellation propagates through `Context.cancellationRequested()` into child
  loops and nested delegations; remaining tasks persisted `CANCELLED`, running tasks
  observed and collected; terminal events include state/error.
- Cross-call dependency resolution: a dependency referring to an earlier
  `delegate_task` call in the same session is resolved from its durable completed/failed
  delegation record; current-call pending dependencies continue to wait for the current
  child result.
- Role/depth guard: TESTER/REVIEWER cannot delegate; maximum nested delegation depth
  (default 2, property `evo-code.delegation.maxDepth`) prevents recursive delegation chains.
- Mutating-tool failure classification: a failed mutating tool fails the child only when
  no produced workspace file exists (matching SessionExecutor completion certification);
  successful child delegations now persist a null error (previously the mutating-failure
  text could be recorded even when the child succeeded).
- Direct tool execution context (`EvoCodeApi.executeTool`) propagates role-based
  `delegationAllowed`, so ARCHITECT/MAIN can delegate while TESTER/REVIEWER cannot.

### 1.3 Process and sandbox lifecycle
- `ExecutionService` timeout uses graceful terminate then force kill on process tree
  (`ProcessHandle.descendants()`), removes sandbox temp dir, marks execution timed out.
- `ProcessSandbox` read-only workspace mode adds workspace as `--ro` only (private
  sandbox temp remains writable).
- `ShellTool` validates working directory existence explicitly.

## 2. Required scenario coverage

| # | Scenario | Coverage / evidence |
|---|---|---|
| 1 | Parent times out while child executes | `LifecycleTimeoutCancellationTest.parentTimesOutWhileChildIsExecutingAndChildBecomesTerminal`; child delegation terminal, session FAILED timeout reason |
| 2 | Child times out independently | `DelegationRuntimeRegressionTest.childTimeoutIsEnforcedAndPropagatedAsStructuredFailure`; `MultiAgentRuntime` child deadline |
| 3 | Parent cancellation propagates to active children | `LifecycleTimeoutCancellationTest.parentCancellationPropagatesToActiveChildAndRecordsReason`; `MultiAgentRuntimeTest.cancellationPropagatesToSubagents` |
| 4 | Child cancellation reflected in parent result | `MultiAgentRuntimeTest.cancellationPropagatesToSubagents`; parent result state `CANCELLED`; `LifecycleTimeoutCancellationTest` message/event assertions |
| 5 | HTTP client disconnect does not leave orphaned work | Product probe `http_disconnect_probe.json` — PASS; `EvoCodeApi` releases session activity/lock before response write; `DelegationHttpLockTest` verifies follow-up usable session |
| 6 | Process timeout terminates actual process tree | `ExecutionServiceTest.timeoutTerminatesActualProcessTree` (spawns background sleep child, verifies dead after timeout) |
| 7 | Nested delegation cancellation through hierarchy | `LifecycleTimeoutCancellationTest.nestedDelegationCancellationPropagatesThroughHierarchy`; all hierarchy delegations terminal non-active |
| 8 | Application shutdown during active delegation | Product probe `shutdown_restart_probe.json` — PASS; simulated restart recovery test `DelegationRecoveryTest.restartRecoveryLeavesNoActiveSessionOrDelegationAndPreservesCompletedWork` |
| 9 | Restart with persisted QUEUED/RUNNING delegation | `DelegationRecoveryTest` (queued + running reconciled to INTERRUPTED/COMPLETED/FAILED; no QUEUED/RUNNING remains) |
| 10 | Duplicate delegation request during active execution | `LifecycleTimeoutCancellationTest.duplicateDelegationDuringActiveExecutionIsRejected` (provider called once, one record) |
| 11 | Repeated continuation after timeout | `LifecycleTimeoutCancellationTest.repeatedContinuationAfterTimeoutSucceedsInSameSession`; `SessionContinuationTest` |
| 12 | Recovery of interrupted sessions | `CrashRecoveryTest`, `SessionContinuationTest` interrupted-RUNNING recovery, `DelegationRecoveryTest` |

## 3. Product-level lifecycle probes (real isolated EVO-Code servers)

Evidence directory: `/tmp/evo-llm-benchmark/phase4/raw/phase_a/`
Script: `/tmp/evo-llm-benchmark/phase4/scripts/phase_a_product_probes.py`

### 3.1 HTTP client disconnect probe — PASS

`http_disconnect_probe.json`: isolated current headless EVO-Code server, fresh home/DB/workspace, session with a long local tool execution. The client sent `POST /api/v1/tools/shell/execute` (`sleep 12`) over a raw TCP connection and closed the socket without reading the response.

Observed checks (all true):

- session API was responsive during the still-running tool (`mid_get_latency_s = 0.011`, state `RUNNING`) — no session lock held across tool execution;
- the shell tool process actually started (Landlock sandbox `SandboxLauncher` → `/bin/bash` → `sleep 12`);
- after completion the session returned to `SUSPENDED` (tool activity released);
- no orphaned `sleep 12` / `bash` sandbox process remained in the server process tree;
- repeated cancellation requests were accepted/idempotent and no stale active work remained.

### 3.2 Shutdown during active delegation and restart probe — PASS

`shutdown_restart_probe.json`: isolated current headless EVO-Code server, fresh home/DB/workspace and real Ollama model `qwen3-coder-30b-32k:latest`. A real production `delegate_task` tool call (`BUILD` child reading `repo/README.md`) was active; the probe waited until durable delegation state was `RUNNING` and then requested `POST /api/v1/server/shutdown`.

Observed checks (all true):

- delegation was active and durable as `RUNNING` before shutdown (`aa5d951d-...`);
- graceful shutdown acknowledged (`scheduled: true`) and completed in 0.506s;
- the server was restarted with the same home/SQLite database;
- after restart the session was reconciled to `FAILED` (no `RUNNING` session remained);
- the in-flight delegation was reconciled to `INTERRUPTED` with error `interrupted at restart`
  and completed timestamp set — no `QUEUED`/`RUNNING` delegation remained;
- the restarted server was usable: a new session executed a shell tool call returning
  `post_restart_ok`.

Restart recovery is performed by `SessionRecoveryService` and `DelegationRecoveryService`
wired at product startup (observed in the server log: recovery pass and delegation
recovery executed before the HTTP listener).

## 4. Acceptance verification results

Focused Java 25 Maven/Tycho verification:

```text
Tests run: 24, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

(Classes: `LifecycleTimeoutCancellationTest`, `ExecutionServiceTest`,
`DelegationRuntimeRegressionTest`, `DelegationRecoveryTest`, `SessionContinuationTest`;
log `/tmp/evo-llm-benchmark/phase4/traces/lifecycle_focused_tests.log`.)

Additional Phase-4 tests added after native tool-calling/delegation depth changes:
`OllamaProviderTest` (native tools), `MultiAgentRuntimeTest`, `OrchestrationWorkflowTest`,
`DelegationRuntimeRegressionTest`, `ToolEngineTest` — all passed in focused runs.

Final full Java 25 Maven/Tycho verification (`/tmp/evo-llm-benchmark/phase4/traces/final_mvn_verify.log`):

```text
Tests run: 434, Failures: 0, Errors: 0, Skipped: 3
BUILD SUCCESS
```

## 5. Remaining risks and limitations

- HTTP disconnect during a synchronous long-running HTTP tool cannot abort an already
  dispatched tool in NanoHTTPD; the product probe confirms the session is not locked, the
  tool activity is released after completion, the session returns to `SUSPENDED`, no
  process is orphaned, and cancellation is accepted idempotently. It does not claim the
  server can detect a dead socket before the response is written.
- Parent session timeout defaults to disabled unless configured; benchmark uses explicit
  task timeout/cancel policy, child deadlines and cleanup.
- Restart reconciliation intentionally marks orphaned in-flight delegations `INTERRUPTED`
  and fails orphaned runs; it does not resume partial child work (documented product
  contract). Completed/terminal delegations are preserved and never re-executed.
- The three skipped tests in the full suite are live-provider/flag tests that require
  external credentials/flags (`DeepSeekLiveSmokeTest`, `EnrLiveIntegrationTest`,
  `LiveOllamaTest`).
