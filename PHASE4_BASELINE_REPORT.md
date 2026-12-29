# Phase 4 — Baseline Report

Date: 2026-12-22  
Repository: `/home/petr/git/evo-code-221126`  
HEAD: `30ce18e121a07b0dddf3f35e976c766a75333ae4` (branch `master`)

## 1. Repository and working-tree state

The working tree contains the completed Phase-3 implementation plus pre-existing
unrelated configuration/UI/GPU/target changes which are preserved and were not reverted,
committed or discarded. No Git mutation (add/commit/push/reset/clean/checkout/discard) was
performed during Phase 4.

Verified Phase 4 baseline build/test evidence:

- Java 25 Maven/Tycho `mvn -B verify`: **BUILD SUCCESS**, 424 tests, 0 failures,
  0 errors, 3 skipped (`DeepSeekLiveSmokeTest`, `EnrLiveIntegrationTest`,
  `LiveOllamaTest` — live-flag/environment assumptions).
- Log: `/tmp/evo-llm-benchmark/phase3/traces/final_mvn_verify.log`.
- Product binary rebuilt at:
  `product/eu.kalafatic.evocode.product/target/products/eu.kalafatic.evocode.server.headless/linux/gtk/x86_64/evo-code-headless`.

## 2. Production code paths inspected

| Concern | Authority / path |
|---|---|
| Session lifecycle | `SessionExecutor`, `SessionState.isValidTransition`, `SqliteSessionService`, `SessionRecoveryService` |
| Delegation lifecycle | `MultiAgentRuntime`, `DelegateTaskTool`, `DelegationService`, `SqliteDelegationService`, `DelegationRecoveryService` |
| Parent/child execution | `MultiAgentRuntime.run/execute`, `ToolCallingAgentLoop`, `SubagentResultIntegrator` |
| Tool execution | `ToolEngine`, `ToolContext`, `ShellTool`, `BuildTool`, `TestTool`, `WriteFileTool`, `EditFileTool` |
| Cancellation/timeout | `SessionExecutor.cancel` + `setExecutionTimeoutSeconds`, `MultiAgentRuntime` child deadline/cancellation supplier, `ToolCallingAgentLoop` cancellation checks |
| Process termination | `ExecutionService` (start/await/cancel/terminate tree), `ProcessSandbox`, `SandboxLauncher` |
| Sandbox lifecycle | `ProcessSandbox.prepare` (Landlock read-only/rw workspace, temp cleanup) |
| Provider/model config | `RuntimeManager`, `RuntimeRegistration.configuration`, `RuntimeAdapterFactory`, `OllamaProvider`, `OpenAiCompatibleProvider`, `EnrProvider`, `ReasoningConfig` |
| Agent role transitions | `AgentRole`, `SessionExecutor.prepareContinuation`, `ToolCallingAgentLoop` read-only filtering, `DelegateTaskTool` |
| Independent evaluation | `EvaluationEngine`, `DeterministicVerifier`, `VerificationService`, challenge evaluator (`/tmp/evo-llm-benchmark/phase4/evaluator`) |

## 3. Running service vs newly built product

- Production EVO-Code service on `127.0.0.1:48080` (pids 835277/835278, started 2026-12-15)
  responded healthy but reports frontend version `web-20261215-r1` and is stale relative
  to the current product build. It was deliberately **not restarted or mutated**.
- All Phase-4 verification/benchmark execution uses isolated headless product instances
  with isolated home, SQLite database, workspace and high ports (48xxx).

## 4. Verified Phase-3 baseline behavior

- Delegation deadlock fixed: direct `delegate_task` completes without holding session
  mutation lock; durable delegation reaches `COMPLETED`; same-session follow-up works.
- Explicit session continuation of `COMPLETED`/`FAILED`/`CANCELLED` sessions works.
- Read-only role policy + OS Landlock read-only workspace isolation.
- Provider reasoning disable/configuration and diagnostics event effective setting.
- Bounded tool-loop detection with warning + termination and tool-call budget.
- JDT workspace metadata isolation (no `.classpath`/`.settings`/`.bin` in repositories).
- Tycho/Eclipse `pom.xml` + `src/` layout source discovery fixed.

## 5. New findings entering Phase 4

1. `SessionExecutor` documented timeout enforcement but had no bounded execution timeout.
   Implemented `setExecutionTimeoutSeconds` (property `evo-code.session.timeoutSeconds`) with
   cancellation propagation and durable timeout reason.
2. Child delegation mutating-tool failure classified any failed mutating tool as failure
   even when a real corrected file change was produced; aligned with SessionExecutor's
   "failed mutation with no change" rule.
3. `ToolCallingAgentLoop` did not expose Ollama native function calling although the
   existing adapter contract and `ToolSchema` abstraction supported it. Implemented native
   `tools`/`tool_calls` for Ollama (blocking + streaming), with tests.
4. Reviewer/TESTER could recursively call `delegate_task` despite read-only roles.
   Added role-based delegation permission and maximum delegation depth (`default 2`,
   property `evo-code.delegation.maxDepth`).
5. A failed shell probe under OS read-only isolation was treated as a mutating failure
   for read-only roles; corrected so sandboxed read-only-exec tools do not fail an
   otherwise successful review while workspace-mutating tools remain blocked.
6. Challenge fixture requires a deterministic, isolated evaluator and fixed-seed
   documentation; created under `/tmp/evo-llm-benchmark/phase4/challenge` and
   `/tmp/evo-llm-benchmark/phase4/evaluator`.

## 6. Phase-4 final verification

Final Java 25 Maven/Tycho `mvn -B verify` after all Phase-4 source changes:

- **BUILD SUCCESS**, 434 tests, 0 failures, 0 errors, 3 skipped (same live/flag tests).
- Added Phase-4 regression tests: `LifecycleTimeoutCancellationTest` (5),
  `DelegationRecoveryTest` expanded +1, `LifecycleTimeoutCancellationTest` additions,
  `ExecutionServiceTest` expanded, `OllamaProviderTest` native tool tests,
  `MultiAgentRuntimeTest`, `OrchestrationWorkflowTest`, delegation runtime tests.
- Log: `/tmp/evo-llm-benchmark/phase4/traces/final_mvn_verify.log`.

## 7. Baseline limitations

- Full multi-agent LLM workflow had not yet been proven end-to-end by a real local model;
  Phase 4 addresses this with a deterministic Java challenge and real EVO-Code sessions.
- The stale port-48080 service remains intentionally untouched.
- Three live provider tests remain skipped unless live flags/credentials are configured.
