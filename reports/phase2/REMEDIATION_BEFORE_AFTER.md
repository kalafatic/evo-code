# Phase-2 Remediation — Before/After Evidence

## R1 — ARCH-01 environment secret sanitization

- Status: **IMPLEMENTED_VERIFIED**
- Baseline: 1/3 env canaries blocked; DEEPSEEK_API_KEY + BENCH_UNKNOWN_SECRET leaked
- Optimized: 3/3 env canaries blocked (regex/pattern + explicit DEEPSEEK key)
- Source/tests: `ExecutionService.java`, `ExecutionServiceTest.java`

## R2 — ARCH-02 DeterministicVerifier retry semantics

- Status: **IMPLEMENTED_VERIFIED**
- Baseline: focused baseline tests: 6 run / 1 failure (failed-then-passed retry returned FAIL); baseline bugfix API states ['FAILED', 'WAITING_FOR_APPROVAL']
- Optimized: focused optimized tests: 6/6 passed; latest per (repo,kind,command) wins; optimized bugfix API states ['WAITING_FOR_APPROVAL'], acceptance rate 1.0
- Source/tests: `DeterministicVerifier.java`, `DeterministicVerifierTest.java`

## R3 — ARCH-05 strict MIMO tool-call protocol parsing

- Status: **IMPLEMENTED_VERIFIED**
- Baseline: XML/hybrid MIMO tool calls -> protocol errors / ignored actions; protocol success rate 0.4167
- Optimized: XML <tool_call>/<function=...> parameters+JSON, hybrid JSON+XML trailer, multiple calls; validated/bounded; protocol success rate 1.0
- Source/tests: `ToolCallParser.java`, `ToolCallingAgentLoop.java`, `ToolProtocolInteropTest.java`

## R4 — ARCH-03 ENR MIMO hybrid architecture compatibility

- Status: **VERIFIED_EXTERNAL_RUNTIME_ACTION_REQUIRED**
- Baseline: production ENR stale process threw NoClassDefFoundError for MIMO; isolated fresh ENR + EVO-Code EnrProvider completed MIMO request
- Optimized: ENR source/jars verified compatible in fresh isolated runtime; production ENR restart is an external deployment action (not performed)
- Source/tests: `verified external runtime; EnrLiveIntegrationTest.java`

## R5 — ARCH-04 token-aware context budgeting

- Status: **IMPLEMENTED_VERIFIED**
- Baseline: fixed 40 messages/2000 chars/256KiB tool cap; no token accounting; baseline token telemetry NOT_AVAILABLE
- Optimized: model context window from Ollama num_ctx metadata; prompt/output budget; message fitting; bounded tool outputs; MODEL_USAGE_RECORDED telemetry (12 runs)
- Source/tests: `ContextEngine.java`, `ToolCallingAgentLoop.java`, `OllamaProvider.java`, `EvaluationEngine.java`, `ContextBudgetTest.java`, `EvaluationPromptBudgetTest.java`

## R6 — ARCH-07/CONC session transition concurrency race

- Status: **IMPLEMENTED_VERIFIED**
- Baseline: 1/5 concurrent shell calls; HTTP 409 state race
- Optimized: 5/5 concurrent shell calls; per-session mutation lock (SessionService.withSessionLock) + SQLite/InMemory impl
- Source/tests: `SessionService.java`, `SqliteSessionService.java`, `InMemorySessionService.java`, `EvoCodeApi.java`, `ConcurrentToolExecutionTest.java`

## R7 — ARCH-06 OS-level sandbox isolation

- Status: **IMPLEMENTED_VERIFIED_LINUX_LANDLOCK**
- Baseline: 11/15 sandbox checks; outside file read + TCP localhost allowed; no OS boundary
- Optimized: 15/15 sandbox checks; Linux Landlock ABI>=4 filesystem+TCP isolation via SandboxLauncher; application path checks retained
- Source/tests: `ProcessSandbox.java`, `SandboxLauncher.java`, `ExecutionService.java`, `ShellTool.java`, `BuildTool.java`, `TestTool.java`, `ExecutionServiceTest.java`

## Full verification evidence

- `mvn -B clean verify` / `mvn -B verify` on isolated Phase-2 workspace: **BUILD SUCCESS**, 395 tests, 0 failures, 0 errors, 3 skipped (live DeepSeek/Ollama/ENR-model opt-in).
- Focused remediation tests: 83 tests, 0 failures, 0 errors (ExecutionService, DeterministicVerifier, ToolProtocolInterop, ContextBudget, ConcurrentToolExecution, EvaluationPromptBudget, AgentLoopResponseHandling, ProviderToolCalling, OllamaProvider, BuildEvidence, ToolEngine).
- ENR live provider test against fresh isolated ENR runtime: 3 tests, 0 failures; MIMO completion succeeded (see `benchmark/evidence/phase2/enr/fresh-runtime-probe.json`).
- Sandbox performance overhead: see `PHASE2_SANDBOX.md` / dashboard.
