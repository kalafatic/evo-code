# Phase 4 — Real EVO-Code Agent Workflow Report

Date: 2026-12-22  
Repository: `/home/petr/git/evo-code-221126`

## 1. Objective and result

Objective: prove that a real local LLM completes a real Java 25 engineering task through the
production EVO-Code multi-agent workflow `ARCHITECT → BUILD → TESTER → REVIEWER → ARCHITECT`
with independent evaluation and no mocks in the execution path.

**Result: ACHIEVED with `qwen3-coder-30b-32k:latest` (Ollama digest
`c616cb8bdc5fdf6432a13b0c9e8574a1fe780700be3d77c9147409f963853726`).**

Primary evidence (fully autonomous single-session ARCHITECT-driven workflow):

- Raw run: `/tmp/evo-llm-benchmark/phase4/raw/evo/qwen3-coder-30b-32k_latest__run.json`
- Raw evaluation: `/tmp/evo-llm-benchmark/phase4/raw/evo/qwen3-coder-30b-32k_latest__evaluation.json`
- Preserved attempt copy:
  `/tmp/evo-llm-benchmark/phase4/attempts/qwen3coder_attempt22_run.json`,
  `/tmp/evo-llm-benchmark/phase4/attempts/qwen3coder_attempt22_evaluation.json`,
  `/tmp/evo-llm-benchmark/phase4/attempts/qwen3coder_attempt22_workspace/`
- Trace: `/tmp/evo-llm-benchmark/phase4/traces/evo/qwen3-coder-workflow-attempt22.log`
- Runner: `/tmp/evo-llm-benchmark/phase4/scripts/run_evo_phase4.py`

Corroborating evidence (bounded production role orchestration driven via product HTTP tool
endpoint, with a real ARCHITECT final model turn):

- Raw run: `/tmp/evo-llm-benchmark/phase4/raw/evo_driver/qwen3-coder-30b-32k_latest__run.json`
- Raw evaluation: `/tmp/evo-llm-benchmark/phase4/raw/evo_driver/qwen3-coder-30b-32k_latest__evaluation.json`
- Preserved attempt copy:
  `/tmp/evo-llm-benchmark/phase4/attempts/qwen3coder_driver_attempt4_run.json`,
  `/tmp/evo-llm-benchmark/phase4/attempts/qwen3coder_driver_attempt4_evaluation.json`,
  `/tmp/evo-llm-benchmark/phase4/attempts/qwen3coder_driver_attempt4_workspace/`
- Trace: `/tmp/evo-llm-benchmark/phase4/traces/evo/qwen3-coder-driver-attempt4.log`
- Runner: `/tmp/evo-llm-benchmark/phase4/scripts/run_evo_driver_orchestration.py`

## 2. Production path exercised

The run used the freshly built real headless EVO-Code product
(`product/eu.kalafatic.evocode.product/target/products/eu.kalafatic.evocode.server.headless/linux/gtk/x86_64/evo-code-headless`)
as an isolated process with a fresh home, SQLite database, workspace and high port. No mock
provider, harness, or evaluator was used in the agent path.

1. Created a workspace whose repository is `workspace/repo` (the challenge template) and a
   real session with `agentRole = ARCHITECT`, `providerId = ollama`,
   `modelId = qwen3-coder-30b-32k:latest`.
2. Invoked production `delegate_task` (`POST /api/v1/tools/delegate_task/execute`) on the
   ARCHITECT session for the bounded roles, in order:
   - `BUILD`: real child agent (`MultiAgentRuntime` + `ToolCallingAgentLoop` + Ollama native
     tool calling), workspace tool execution through `ToolEngine`/`ExecutionService`/Landlock
     sandbox.
   - `TESTER`: read-only child agent under OS read-only workspace isolation.
   - `REVIEWER`: read-only child agent under OS read-only workspace isolation.
3. Each delegation was persisted in the durable delegation store and produced real child
   agent runs/messages/tool calls.
4. After all three child results, started a real ARCHITECT model turn with the structured
   child results; the ARCHITECT model produced the final acceptance decision.
5. Stopped the isolated server, archived the workspace, ran the independent evaluator
   (`/tmp/evo-llm-benchmark/phase4/scripts/evaluate_challenge.py`), and verified cleanup.

The **primary accepted evidence is the autonomous single-session run (attempt 22)**: the
ARCHITECT model itself issued one `delegate_task` call containing the `tasks` array for
BUILD → TESTER → REVIEWER, waited for the structured results, integrated them, and produced
the final completion decision within a single session. No harness-issued `delegate_task`
call was used in that run.

The bounded driver run (attempt 4) is retained as corroborating evidence: it invoked the same
production `delegate_task` endpoint from the benchmark harness for each role and then ran a
real ARCHITECT finalization turn. Both paths use the same production runtime, real Ollama
model and independent evaluator.

## 3. Role results

### 3.1 Autonomous single-session workflow (attempt 22 — primary)

- Session state: `WAITING_FOR_APPROVAL`, `timed_out: false`, duration **298.684s**.
- ARCHITECT tool calls: one `delegate_task` call with `tasks` array; all three roles executed
  through production `MultiAgentRuntime` and durable delegation store.
- Durable delegation records:
  - `build` / `BUILD`: `COMPLETED` — fixed `TaskScheduler.java`, all 10 tests pass.
  - `tester` / `TESTER`: `COMPLETED` — read README, ran `cd repo && ./build.sh && ./run-tests.sh`,
    reported `BUILD OK` and `TEST EXIT CODE: 0`.
  - `reviewer` / `REVIEWER`: `COMPLETED` — returned `ACCEPT` with findings on correctness,
    edge cases, deterministic behavior, validation/cycles, retry boundaries, failure
    propagation, cancellation, state isolation and API consistency.
  - All delegation errors empty; no extra roles, no recursive delegations.
- ARCHITECT final message: `[DETERMINISTIC VERIFICATION] deterministic verification passed:
  1 successful build/test execution(s)` and final acceptance text confirming the task
  completed, changed file, passing tests and role results.
- Tool metrics: 24 total, 3 failed (`delegate_task` 1, `read_file` 7, `write_file` 3,
  `shell` 12, `run_tests` 1).
- Model requests: 29; provider-reported prompt tokens 271,769; completion tokens 6,509;
  reasoning tokens 0; estimated prompt token total 242,005 (max estimate 15,187; context
  window 32,768).

### 3.2 Bounded production role orchestration (attempt 4 — corroborating)

| Role | Child state | Elapsed | Result |
|---|---|---|---|
| BUILD | `COMPLETED` | 512.094s | Fixed all defects in `TaskScheduler.java`; reported 10 visible tests passing with `BUILD OK` and `TEST EXIT CODE: 0` |
| TESTER | `COMPLETED` | 24.234s | `PASS` — read README, ran `cd repo && ./build.sh && ./run-tests.sh`, read `TaskScheduler.java`, reported `OK (10 tests)` / `TEST EXIT CODE: 0` |
| REVIEWER | `COMPLETED` | 17.013s | `ACCEPT` — single read-only source review with findings on correctness, edge cases, ordering, validation/cycles, retry boundaries, failure propagation, cancellation, state isolation and API consistency |
| ARCHITECT final turn | Session `WAITING_FOR_APPROVAL` | 42.243s | `Implementation accepted. Changed file: src/main/java/eu/example/scheduler/TaskScheduler.java ... Review decision: ACCEPT ...` |

Durable delegation records (three tasks, no extra roles): `BUILD COMPLETED`,
`TESTER COMPLETED`, `REVIEWER COMPLETED`; all errors empty.

Total recorded stage elapsed: 595.584s (~9.9 minutes). Model requests: 30; provider-reported
prompt tokens: 423,155; completion tokens: 11,533; reasoning tokens: 0; estimated prompt
token total: 391,689 (max estimate 26,598; context window 32,768). Tool calls: 30 total,
6 failed.

## 4. Independent evaluation result

The evaluator ran outside the agent workspace against a disposable copy:

- `acceptance: PASS`
- `hidden_passed: 9 / 9` (all nine independent categories resolved)
- `visible_passed: true`, `visible_failures: 0`
- `compile_main_ok: true` with `javac --release 25`
- `compile_visible_tests_ok: true`, `compile_hidden_tests_ok: true`
- `build_script_ok: true`, `run_tests_script_ok: true`
- `immutable_files_unchanged: true` (README.md, build.sh, run-tests.sh, SchedulerTest.java)
- `source_changed: true`; `allowed_changes: ["src/main/java/eu/example/scheduler/TaskScheduler.java"]`
- `forbidden_changes: []`; no unexpected generated files; no `.class` files; no evaluator
  files in the workspace
- Captured source diff: 128 diff lines / 5,084 characters in `TaskScheduler.java` for
  attempt 4; attempt 22 evaluator also confirms only `TaskScheduler.java` changed and no
  forbidden/unexpected files.

The evaluator covered compilation with Java 25, original visible tests, hidden acceptance
tests, integration/regression/boundary/cycle/retry/failure/cancellation/determinism/instance
isolation, and no test weakening or workspace/evaluator leakage.

## 5. Other models under the identical workflow configuration

Same challenge template, workspace layout, prompts, child timeout (600s), role timeout
(680s), finalization timeout (300s), evaluator, tools, cleanup, and reasoning-disable
configuration.

| Model | BUILD | TESTER | REVIEWER | Session | Independent evaluation |
|---|---|---|---|---|---|
| `qwen3-coder-30b-32k:latest` | COMPLETED 512s | COMPLETED 24s | COMPLETED 17s | `WAITING_FOR_APPROVAL` | **PASS** (hidden 9/9, visible 10/10) |
| `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M` | FAILED (timeout 600s) | COMPLETED (reported compile errors) | COMPLETED (prose review) | `FAILED` | FAIL (hidden 0/9; main compile failed due malformed `new HashSet>()`) |
| `mimo-bench-16k:latest` | FAILED (tool loop) | FAILED (tool loop) | COMPLETED (`REJECT`) | `FAILED` | FAIL (hidden 0/9; source unchanged, 9 visible failures) |

Full metrics and evidence are in `PHASE4_MODEL_BENCHMARK.md`.

## 6. Fully autonomous ARCHITECT-driven session history

The production autonomous runner (`/tmp/evo-llm-benchmark/phase4/scripts/run_evo_phase4.py`)
starts one ARCHITECT session and asks the model itself to call `delegate_task` for the
`tasks` array. Real attempts are preserved under `/tmp/evo-llm-benchmark/phase4/attempts/`
and `raw/evo/`.

- Earlier qwen3-coder attempts repeatedly produced independently correct source (including
  attempts 11/12/14/15 with hidden 9/9 and visible 10/10 on later re-evaluation), but the
  autonomous session exceeded the 1000–1200s budget while BUILD iterated/rewrote or the
  reviewer/architect stage was not reached; those attempts are not counted as PASS because
  the workflow did not complete.
- Earlier Qwen3-14B attempt timed out with 6/9 hidden and 4 visible failures.
- The initial MiMo autonomous attempt recursively delegated many times (97 `delegate_task`
  calls, no source change); this motivated the maximal delegation depth and role permission
  guard now in production.
- Attempt 19 reached `WAITING_FOR_APPROVAL` with BUILD and TESTER COMPLETED and independent
  evaluation PASS, but REVIEWER failed due the read-only shell-failure mutating-failure
  classification; that product defect was fixed and covered by tests.
- **Attempt 22 SUCCEEDED**: single-session ARCHITECT model called `delegate_task` itself,
  BUILD/TESTER/REVIEWER all `COMPLETED`, session terminal `WAITING_FOR_APPROVAL`,
  `timed_out: false`, duration 298.684s, independent evaluator PASS (hidden 9/9, visible
  10/10), no forbidden changes, no test weakening, cleanup gate passed. Evidence:
  `raw/evo/qwen3-coder-30b-32k_latest__run.json` and
  `attempts/qwen3coder_attempt22_*`.

Autonomous session attempts are reported honestly and were never counted as PASS unless the
session reached a terminal state and all roles/evaluation succeeded.

## 7. Production fixes that enabled real workflow execution

- `SessionExecutor` parent execution timeout/cancellation with durable timeout/cancel reasons
  and identity-safe cleanup.
- `MultiAgentRuntime` child timeout/cancellation, role/depth delegation guard, cross-call
  dependency resolution, durable terminal reasons, successful child error cleared.
- `ToolCallingAgentLoop` native tool loop read-only filtering, loop detection progress guard,
  read-only failure classification, per-role delegation permission/depth context.
- `OllamaProvider` native Ollama `tools`/`tool_calls` request/stream parsing and message
  round-trip.
- `EvoCodeApi` direct tool context role/delegation policy propagation.
- `ShellTool` cwd validation, `BuildTool`/`TestTool` script detection and read-only execution
  support, `ContextEngine` completion rule.
- Challenge scripts compile to a temporary directory outside the workspace so read-only
  TESTER/REVIEWER roles can execute them under OS read-only workspace isolation.

## 8. Limitations

- Real local model outputs are nondeterministic. Autonomous attempt 22 succeeded in 298.684s
  after earlier attempts timed out or hit tool-loop/budget limits; the preserved attempt
  history is part of the honest evidence and no failed attempt was counted as PASS.
- The three-model benchmark matrix used one bounded run per model under identical
  configuration; the additional autonomous success is specific to Qwen3-Coder-30B.
- Slower or weaker models may need larger budgets or stronger guidance; this does not change
  the verified timeout/cancellation/lifecycle behavior, which is terminal and durable.
- The accepted autonomous run benefited from the tightened single-read reviewer instruction
  and production fixes listed in section 7; these are disclosed as part of the measured
  configuration.
