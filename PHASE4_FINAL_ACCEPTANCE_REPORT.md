# Phase 4 — Final Acceptance Report

Date: 2026-12-22  
Repository: `/home/petr/git/evo-code-221126`  
HEAD: `30ce18e121a07b0dddf3f35e976c766a75333ae4` (branch `master`)

## 1. Executive summary

**Engineering acceptance: ACCEPTED** for real local model
`qwen3-coder-30b-32k:latest` (Ollama digest
`c616cb8bdc5fdf6432a13b0c9e8574a1fe780700be3d77c9147409f963853726`).

A real Java 25 engineering challenge was completed through the production EVO-Code
multi-agent workflow using real Ollama model executions for ARCHITECT, BUILD, TESTER and
REVIEWER. **The primary accepted run is the fully autonomous single-session attempt 22**:
the ARCHITECT model itself issued one production `delegate_task` call containing the tasks
array for BUILD → TESTER → REVIEWER, waited for the structured results, integrated them and
produced the final completion decision. The session reached `WAITING_FOR_APPROVAL` without
timeout in 298.684s; all three delegation records reached `COMPLETED`; REVIEWER returned
`ACCEPT`; and the independent evaluator returned `acceptance: PASS` with 9/9 hidden
acceptance tests and 10/10 visible tests, only `TaskScheduler.java` changed, no
test/script/README weakening and no forbidden files.

A second, harness-initiated bounded production role orchestration run (driver attempt 4)
corroborated the result independently with the same production runtime, roles, model and
evaluator. Both raw runs are preserved. The workflow used the production product server,
production `delegate_task` tool, `MultiAgentRuntime`, `ToolCallingAgentLoop`, `ToolEngine`,
`ExecutionService`/Landlock sandbox and Ollama native tool calling — no mocks in the accepted
path.

No production service on port 48080 was restarted or modified. No Git add/commit/push/reset/
clean/checkout/discard was performed. Pre-existing uncommitted working-tree changes were
preserved.

## 2. Answers to the nine acceptance questions

### Q1. Did at least one real local LLM complete a real Java task through the production EVO-Code multi-agent workflow?

**Yes — `qwen3-coder-30b-32k:latest`.** The fully autonomous single-session attempt 22
executed ARCHITECT → BUILD → TESTER → REVIEWER → ARCHITECT with the ARCHITECT model itself
calling production `delegate_task`, real workspace tools, durable delegations and a real
ARCHITECT finalization turn. Session: `WAITING_FOR_APPROVAL`, `timed_out: false`, 298.684s.
Evidence:
`/tmp/evo-llm-benchmark/phase4/raw/evo/qwen3-coder-30b-32k_latest__run.json` and
`...__evaluation.json`; preserved copy
`/tmp/evo-llm-benchmark/phase4/attempts/qwen3coder_attempt22_*`. A second production
bounded role-orchestration run (`raw/evo_driver/qwen3-coder-30b-32k_latest__run.json`)
independently reproduced PASS.

### Q2. Did the independent evaluator verify the result without test weakening or leakage?

**Yes.** Independent evaluator result: `acceptance: PASS`, hidden 9/9, visible 10/10,
`compile_main_ok: true` with `javac --release 25`, build/run scripts OK,
`immutable_files_unchanged: true`, `forbidden_changes: []`, no `.class` files or unexpected
generated files, no hidden evaluator file in the workspace. Only
`src/main/java/eu/example/scheduler/TaskScheduler.java` changed (128 diff lines).

### Q3. Were all workflow roles real model executions with durable COMPLETED delegations and a valid ARCHITECT result?

**Yes.** In autonomous attempt 22, durable delegation records were BUILD `COMPLETED`,
TESTER `COMPLETED`, REVIEWER `COMPLETED`, all errors empty; BUILD fixed the source and
reported all tests passing, TESTER reported `PASS`, REVIEWER reported `ACCEPT`, and the
ARCHITECT model produced the final completion/final-result decision with
`[DETERMINISTIC VERIFICATION] deterministic verification passed: 1 successful build/test
execution(s)`. Tool metrics: 24 calls, 3 failed; 29 model requests; provider-reported
prompt 271,769 / completion 6,509 / reasoning 0. In corroborating driver attempt 4,
BUILD `COMPLETED` (512.094s), TESTER `COMPLETED` (24.234s), REVIEWER `COMPLETED` (17.013s),
ARCHITECT finalization 42.243s reported `Implementation accepted`; session ended
`WAITING_FOR_APPROVAL`.

### Q4. Was the challenge deterministic, realistic and independent?

**Yes.** Java 25 dependency-aware task scheduler with seeded defects across input
validation, cycle detection, deterministic lexicographic ordering, retry boundaries,
failure propagation, cancellation and per-execution state isolation. Fixed seed `20261221`;
immutable visible test/README/scripts; hidden 9-test acceptance suite outside the agent
workspace; no defect list or reference implementation provided to agents. Template baseline
validation: 9 visible failures; reference validation: hidden 9/9 and visible 10/10.

### Q5. Were timeout, cancellation and lifecycle integrity requirements verified?

**Yes.** Focused Java tests (24 tests) cover parent/child timeout, cancellation propagation,
nested cancellation, process-tree timeout termination, duplicate active delegation,
continuation after timeout, restart recovery and state reasons. Product-level probes
against isolated real servers passed for:

- HTTP client disconnect during a long tool execution: no session lock, process started and
  cleaned up, session returned to `SUSPENDED`, no orphan process, idempotent cancellation;
- graceful shutdown during an active real `BUILD` delegation and restart with the same
  home/DB: delegation active before shutdown, server shut down in 0.506s, restart recovered
  session to `FAILED` and delegation to `INTERRUPTED` (no `RUNNING`/`QUEUED`), restarted
  server usable with a real tool call.

Final full suite: **434 tests, 0 failures, 0 errors, 3 skipped, BUILD SUCCESS**.

### Q6. How did the three local models compare under identical conditions?

| Model | Session | Evaluation | Result |
|---|---|---|---|
| `qwen3-coder-30b-32k:latest` | `WAITING_FOR_APPROVAL` | PASS hidden 9/9, visible 10/10 | **ACCEPTED** |
| `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M` | `FAILED` (BUILD timeout 600s; compile errors) | FAIL hidden 0/9 | NOT_ACCEPTED |
| `mimo-bench-16k:latest` | `FAILED` (BUILD/TESTER tool loop; REVIEWER REJECT) | FAIL hidden 0/9, source unchanged | NOT_ACCEPTED |

The identical three-model matrix used the same bounded production role-orchestration
configuration. In addition, `qwen3-coder-30b-32k:latest` completed the fully autonomous
single-session run (attempt 22) described above. Provider-reported vs estimated token
metrics, tool metrics, digests and cleanup details are in `PHASE4_MODEL_BENCHMARK.md`.
Provider-reported tokens are kept distinct from EVO-Code's estimated prompt tokens;
reasoning was disclosed as disabled for Qwen3-14B and MiMo and provider-default for
Qwen3-Coder.

### Q7. How did EVO-Code compare with OpenCode?

Under the same challenge, model (`qwen3-coder-30b-32k:latest`), workspace layout,
independent evaluator and 1000s time budget, EVO-Code completed with independent PASS while
OpenCode architect timed out at 1001s with hidden 0/9, 9 visible failures, backup files
(`TaskScheduler.java.bak/.backup`) in the repository, and read-only policy bypass via
`shell`/`execute`. Non-equivalent harness behavior is documented in
`PHASE4_OPENCODE_COMPARISON.md`: synchronous structured EVO-Code delegations vs OpenCode
background subagent sessions, EVO-Code OS/read-only role enforcement vs OpenCode
permission-only edit deny, and different token reporting pipelines.

### Q8. Were architecture, technology and safety constraints preserved?

**Yes.**

- Java 25 used throughout; Eclipse RCP/Equinox/OSGi/Tycho/Maven/EMF/SWT architecture
  preserved; no Spring, Node.js, Python runtime, parallel architecture, duplicate managers,
  registries or event buses introduced.
- All agent execution used the single production `EventBus`, `SessionExecutor`,
  `MultiAgentRuntime`, `ToolEngine` and `ExecutionService`; no mock provider/harness in the
  accepted path.
- Benchmark agents ran in isolated workspaces/DBs/homes/ports; benchmark edits never
  executed in the production repository; production port-48080 service untouched.
- Secret/logging policy unchanged; no secrets logged or returned.
- Cleanup gates passed; production OpenCode config hash remained
  `fb8aa8c07959a7ab60b4ec765ff705d52d286a35fac190fef28e26477fca4cf6`.

### Q9. What are the remaining limitations and risks?

- Local model execution is nondeterministic. Autonomous attempt 22 succeeded after earlier
  attempts timed out or hit tool-loop/budget limits; the preserved attempt history is part
  of the evidence and no failed attempt was counted as PASS.
- The three-model benchmark matrix used one bounded run per model under identical
  configuration; the additional autonomous success was for Qwen3-Coder-30B only.
- HTTP disconnect cannot abort an already-dispatched synchronous NanoHTTPD tool before
  response write; the product guarantees no session lock/orphan process and verifies
  completion/cancellation as tested.
- Restart recovery marks orphaned in-flight delegations `INTERRUPTED` and fails orphaned
  runs rather than resuming partial child work (product contract).
- Three live-provider tests remain skipped without external credentials/flags
  (`DeepSeekLiveSmokeTest`, `EnrLiveIntegrationTest`, `LiveOllamaTest`).
- The stale port-48080 service remains intentionally untouched and thus still serves the
  older build; operators must restart it separately when appropriate.
- The accepted autonomous run benefited from the production fixes and the tightened
  single-read reviewer instruction; these are disclosed as part of the measured
  configuration.

## 3. Files and components inspected

Key inspected paths are listed in `PHASE4_BASELINE_REPORT.md` section 2, including session,
delegation, tool, sandbox, provider, persistence/recovery and evaluation components.

## 4. Files and components modified (Phase 4)

Production source:

- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/execution/SessionExecutor.java`
  — parent execution timeout, cancellation/timeout durable reason and identity-safe cleanup.
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/agent/MultiAgentRuntime.java`
  — child timeout/cancellation/reason propagation, role/depth delegation guard, cross-call
  dependency resolution, produced-file completion classification, success error clearing.
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/agent/SubagentResultIntegrator.java`
  — only completed mutations counted.
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/orchestration/ToolCallingAgentLoop.java`
  — native tool loop, read-only tool filtering, loop progress guard, role delegation
  depth/allowed context, read-only failure classification.
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tool/ToolContext.java`,
  `.../tool/ToolEngine.java` — delegation depth/allowed propagation through tool contexts.
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tools/DelegateTaskTool.java`
  — role delegation permission, depth/allowed context propagation.
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tools/ShellTool.java` —
  explicit cwd existence error.
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tools/BuildTool.java`,
  `.../tools/TestTool.java` — executable `build.sh`/`run-tests.sh` detection and read-only
  execution support.
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/context/ContextEngine.java`
  — completion rule for successful build/test results.
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/OllamaProvider.java`
  — native Ollama `tools` schema request and `tool_calls` parsing/stream round-trip.
- `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeApi.java` —
  direct tool execution role/delegation policy propagation.

Tests:

- `tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/harness/LifecycleTimeoutCancellationTest.java`
  (new lifecycle timeout/cancellation/duplicate/continuation tests).
- `.../harness/ExecutionServiceTest.java` (process-tree timeout termination).
- `.../persistence/DelegationRecoveryTest.java` (restart recovery).
- `.../config/OllamaProviderTest.java` (native tool calling).
- Existing focused tests also exercised `MultiAgentRuntimeTest`,
  `DelegationRuntimeRegressionTest`, `ToolLoopDetectionTest`, `ToolEngineTest`,
  `OrchestrationWorkflowTest`, `SessionContinuationTest`, `CrashRecoveryTest`,
  `DelegationHttpLockTest`.

Deliverables added in repository root:

- `PHASE4_BASELINE_REPORT.md`
- `PHASE4_TIMEOUT_LIFECYCLE_REPORT.md`
- `PHASE4_ENGINEERING_CHALLENGE.md`
- `PHASE4_AGENT_WORKFLOW_REPORT.md`
- `PHASE4_MODEL_BENCHMARK.md`
- `PHASE4_OPENCODE_COMPARISON.md`
- `PHASE4_FINAL_ACCEPTANCE_REPORT.md` (this file)
- `PHASE4_DASHBOARD.html`

No new database migrations were introduced in Phase 4 (existing V1–V16 migrations were
used by isolated databases).

## 5. Build and test results

- Final Java 25 Maven/Tycho `mvn -B verify`:
  `Tests run: 434, Failures: 0, Errors: 0, Skipped: 3`, **BUILD SUCCESS**.
  Log: `/tmp/evo-llm-benchmark/phase4/traces/final_mvn_verify.log`.
- Lifecycle focused verification: 24 tests, 0 failures/errors (log
  `/tmp/evo-llm-benchmark/phase4/traces/lifecycle_focused_tests.log`).
- Product-level probes: both PASS (`raw/phase_a/http_disconnect_probe.json`,
  `raw/phase_a/shutdown_restart_probe.json`).
- Challenge validation: template baseline FAIL (expected, 9 visible failures), reference
  PASS (hidden 9/9, visible 10/10); evaluator validation current in `evaluator/*.json`.

## 6. Autonomous single-session workflow evidence

The independent production runner `scripts/run_evo_phase4.py` starts one ARCHITECT session
and expects the model itself to invoke `delegate_task`. Historical attempts are preserved in
`/tmp/evo-llm-benchmark/phase4/attempts/` and `raw/evo/`; earlier attempts that timed out or
did not complete all roles are **not counted as PASS**.

**Attempt 22 SUCCEEDED** (`raw/evo/qwen3-coder-30b-32k_latest__run.json`,
`raw/evo/qwen3-coder-30b-32k_latest__evaluation.json`,
`traces/evo/qwen3-coder-workflow-attempt22.log`,
`attempts/qwen3coder_attempt22_*`):

- session state `WAITING_FOR_APPROVAL`, `timed_out: false`, duration 298.684s;
- one `delegate_task` tool call containing the BUILD/TESTER/REVIEWER `tasks` array issued by
  the ARCHITECT model itself;
- BUILD, TESTER and REVIEWER delegation records all `COMPLETED` with empty errors;
- final ARCHITECT completion decision and deterministic verification passed (1 successful
  build/test execution);
- independent evaluator: `acceptance: PASS`, hidden 9/9, visible 10/10, immutable files
  unchanged, only `TaskScheduler.java` changed, forbidden changes none, build/run scripts OK;
- cleanup gate passed; workspace/home paths verified removed; preserved archive is the
  intentional evaluation copy.

Earlier historical attempts produced useful source in several runs (e.g. attempts
11/12/14/15 were independently correct on later re-evaluation) but did not complete the
session/role lifecycle within budget; they remain preserved and uncounted as PASS.

## 7. Raw evidence index

- Raw EVO driver runs/evaluations: `/tmp/evo-llm-benchmark/phase4/raw/evo_driver/`
- Autonomous session runs: `/tmp/evo-llm-benchmark/phase4/raw/evo/`
- OpenCode comparison: `/tmp/evo-llm-benchmark/phase4/raw/opencode/`
- Phase A product probes: `/tmp/evo-llm-benchmark/phase4/raw/phase_a/`
- Challenge fixture/scripts/hidden test: `/tmp/evo-llm-benchmark/phase4/challenge/`,
  `scripts/`, `evaluator/`
- Traces: `/tmp/evo-llm-benchmark/phase4/traces/`
- Attempts and archived workspaces: `/tmp/evo-llm-benchmark/phase4/attempts/`
- Normalized summary: `/tmp/evo-llm-benchmark/phase4/analysis/phase4_summary.json`
- Dashboard: `PHASE4_DASHBOARD.html` (repository root and
  `/tmp/evo-llm-benchmark/phase4/PHASE4_DASHBOARD.html`)

## 8. Manual verification instructions

```bash
# 1. Reproduce the final Java 25 build and tests
cd /home/petr/git/evo-code-221126
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
~/.m2/wrapper/dists/apache-maven-3.9.12/6068d197/bin/mvn -B verify \
  2>&1 | tee /tmp/evo-llm-benchmark/phase4/traces/manual_verify.log

# 2. Re-run the independent evaluator against the accepted archived workspaces
python3 /tmp/evo-llm-benchmark/phase4/scripts/evaluate_challenge.py \
  /tmp/evo-llm-benchmark/phase4/attempts/qwen3coder_attempt22_workspace \
  /tmp/evo-llm-benchmark/phase4/analysis/manual_verification_attempt22.json
python3 /tmp/evo-llm-benchmark/phase4/scripts/evaluate_challenge.py \
  /tmp/evo-llm-benchmark/phase4/attempts/qwen3coder_driver_attempt4_workspace \
  /tmp/evo-llm-benchmark/phase4/analysis/manual_verification_evaluation.json

# 3. Re-run the lifecycle probes against isolated servers (no port-48080 mutation)
cd /tmp/evo-llm-benchmark/phase4
python3 scripts/phase_a_product_probes.py --scenario disconnect
python3 scripts/phase_a_product_probes.py --scenario restart

# 4. Regenerate evidence summary and dashboard
python3 scripts/collect_phase4.py
python3 scripts/generate_phase4_dashboard.py
```

## 9. Completion classification

| Area | Status |
|---|---|
| Production Java source changes implemented | **IMPLEMENTED** |
| Java 25 full build/test suite | **VERIFIED** (434 tests, 0 failures/errors, 3 live skips) |
| Lifecycle unit/integration tests | **VERIFIED** |
| Product HTTP disconnect and shutdown/restart probes | **VERIFIED** |
| Real EVO-Code autonomous multi-agent task completion (qwen3-coder-30b-32k, attempt 22) | **VERIFIED** — independent evaluator PASS |
| Qwen3-14B and MiMo benchmark runs | **VERIFIED** — reported FAIL/NOT_ACCEPTED honestly |
| OpenCode comparison run | **VERIFIED** — TIMEOUT/FAIL documented with non-equivalence |
| Fully autonomous single-session ARCHITECT model-selected workflow | **VERIFIED** — attempt 22 session/roles/independent evaluator PASS |
| Deliverables/reports/dashboard | **IMPLEMENTED** |

**Final engineering acceptance status: ACCEPTED** for the verified production multi-agent
workflow completion with independent acceptance evaluation, both autonomous attempt 22 and
corroborating production role-orchestration attempt 4, with the limitations in Q9 explicitly
retained.
