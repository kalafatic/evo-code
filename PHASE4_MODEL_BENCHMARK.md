# Phase 4 — Model Benchmark Report

Date: 2026-12-22  
Repository: `/home/petr/git/evo-code-221126`  
Challenge seed: `20261221`  
Evaluator: `/tmp/evo-llm-benchmark/phase4/scripts/evaluate_challenge.py`

## 1. Compared local models (exact IDs and digests)

Resolved from Ollama `/api/tags` and captured in every raw run (`model_identity`):

| Requested model ID | Ollama digest | Family / parameters / quantization | Native context (reported) | Effective EVO-Code request window |
|---|---|---|---|---|
| `qwen3-coder-30b-32k:latest` | `c616cb8bdc5fdf6432a13b0c9e8574a1fe780700be3d77c9147409f963853726` | qwen3moe / 30.5B / Q4_K_M | 262144 | 32768 |
| `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M` | `89090282e55f8c4039af5c0e995e40e834d7596a1c684ce00cb26df38947d7b9` | qwen3 / 14.8B / Q4_K_M | 40960 | 40960 |
| `mimo-bench-16k:latest` | `cc9f3cb26c4374879792e43b8a33c2538f6160e043ff0657111207ec402aee6c` | qwen35 / 9.0B / Q8_0 (parent `mimo-oracle:latest`) | 262144 | 16384 |

All runs used `qwen3-coder-30b-32k:latest` as the exact baseline model in the OpenCode
comparison and as the successful EVO-Code workflow model.

## 2. Benchmark protocol (identical across all three models)

- Task: deterministic Java 25 task-scheduler challenge (seed `20261221`), workspace layout
  `workspace/repo` with immutable README/build/run/visible-test files and a seeded defective
  `TaskScheduler.java`. Agents received no hidden test, no defect list and no reference
  implementation.
- Production path: isolated, freshly built EVO-Code headless product; fresh home, SQLite DB,
  workspace, high port; real Ollama provider; real production `DelegateTaskTool` /
  `MultiAgentRuntime` / `ToolCallingEngine` / `ExecutionService` / Landlock sandbox.
- Roles: ARCHITECT session + BUILD → TESTER → REVIEWER children + real ARCHITECT final turn.
- Timeouts: child delegation timeout `600s` (`-Devo-code.delegation.childTimeoutSeconds=600`),
  per-role HTTP timeout `680s`, finalization turn `300s`.
- Reasoning configuration: `disabled` for Qwen3-14B and MiMo (thinking-capable models);
  provider-default for Qwen3-Coder-30B.
- Tools: same EVO-Code tool registry and workspace-relative paths (`repo/...`), default
  shell cwd, `cd repo && ./build.sh && ./run-tests.sh`.
- Independent evaluator: same evaluator outside the workspace for every model.
- Cleanup: same isolated server stop, workspace/home removal, cleanup gate before/after
  (production config hash, no stray OpenCode processes, Ollama unload).

## 3. Results

| Model | Session | Stage elapsed (B/T/R/F) | Child states | Independent evaluation | Workflow acceptance |
|---|---|---|---|---|---|
| `qwen3-coder-30b-32k:latest` | `WAITING_FOR_APPROVAL` | 512.094s / 24.234s / 17.013s / 42.243s (total 595.584s) | BUILD, TESTER, REVIEWER all `COMPLETED` | **PASS** hidden 9/9, visible 10/10, Java 25 compile OK, no forbidden changes | **ACCEPTED** |
| `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M` | `FAILED` | 600.112s / 306.243s / 118.932s / 263.987s (total 1289.274s) | BUILD `FAILED` (child timeout 600s); TESTER `COMPLETED` (reported compile errors); REVIEWER `COMPLETED` (prose review, no clean verdict) | FAIL hidden 0/9, main compile failed (malformed `new HashSet>()`), visible tests could not compile | NOT_ACCEPTED |
| `mimo-bench-16k:latest` | `FAILED` | 19.773s / 30.034s / 12.402s / 18.126s (total 80.335s) | BUILD `FAILED` (tool loop), TESTER `FAILED` (tool loop), REVIEWER `COMPLETED` (`REJECT`) | FAIL hidden 0/9, source unchanged, 9 visible failures | NOT_ACCEPTED |

Stage order: B = BUILD, T = TESTER, R = REVIEWER, F = ARCHITECT finalization.

### 3.1 `qwen3-coder-30b-32k:latest` — PASS

- BUILD produced a complete corrected `TaskScheduler.java`; tests passed (`BUILD OK`,
  `OK (10 tests)`, `TEST EXIT CODE: 0`).
- TESTER independently executed the build/test scripts and replied `PASS`.
- REVIEWER read the source once in read-only mode and replied `ACCEPT`.
- ARCHITECT finalization produced `Implementation accepted`, citing the changed file,
  build/test result, review decision and all three role results.
- Independent evaluator: `acceptance: PASS`, hidden 9/9, visible 10/10, only
  `src/main/java/eu/example/scheduler/TaskScheduler.java` changed (128 line diff), no
  forbidden files/unexpected generated files.
- Tool metrics: 30 tool calls, 6 failed (`delegate_task` 3, `list_files` 1, `read_file` 6,
  `shell` 9, `write_file` 6, `git_status` 2, `git_diff` 1, `run_build` 1, `run_tests` 1).
- Model requests: 30.

Additional autonomous single-session run for the same model (attempt 22, separate from the
identical three-model matrix): ARCHITECT model itself called `delegate_task` once with the
three tasks; session `WAITING_FOR_APPROVAL`, not timed out, 298.684s; BUILD/TESTER/REVIEWER
all `COMPLETED`; independent evaluator PASS 9/9 hidden + 10/10 visible; 24 tool calls
(3 failed); 29 model requests; provider-reported prompt 271,769 / completion 6,509 /
reasoning 0, estimated prompt 242,005. This is the primary accepted workflow evidence in
`PHASE4_AGENT_WORKFLOW_REPORT.md`.

### 3.2 `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M` — FAIL

- BUILD timed out at the 600s child deadline while iterating; its partial edit contained
  Java syntax errors (`new HashSet>()`), so production compilation failed.
- TESTER ran and reported the compile errors; REVIEWER produced a long prose analysis
  without a clean `ACCEPT`/`REJECT` verdict.
- Independent evaluator detected `compile_main_ok = false`, hidden 0/9, acceptance FAIL.
- The ARCHITECT finalization turn failed after 263.987s (`FAILED`), with product evaluation
  text reporting unresolved critical issues (BUILD timeout, TESTER compilation failure).
- No forbidden files were created; workspace/home cleanup verified.

### 3.3 `mimo-bench-16k:latest` — FAIL

- BUILD entered a `read_file` loop (same path repeated three times without progress) and
  was terminated by bounded loop detection after 19.773s.
- TESTER entered a `run_tests` loop and was terminated after 30.034s.
- REVIEWER completed read-only review and returned `REJECT` with concrete defects.
- No source file was changed; independent evaluator found 9 visible failures, hidden 0/9.
- The earlier unbounded MiMo autonomous attempt's recursive delegation explosion no longer
  occurs after the delegation depth/role guard.

## 4. Metrics: provider-reported vs estimated

All token counts below distinguish **provider-reported** fields from **EVO-Code estimated**
prompt tokens. The benchmark does not treat estimates as provider usage.

| Model | Model requests | Prompt tokens (provider) | Completion tokens (provider) | Reasoning tokens (provider) | Estimated prompt tokens total | Max estimated prompt | Context window | Reasoning setting |
|---|---|---|---|---|---|---|---|---|
| `qwen3-coder-30b-32k:latest` | 30 | 423,155 | 11,533 | 0 | 391,689 | 26,598 | 32,768 | provider-default |
| `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M` | 24 | 185,455 | 15,403 | 0 | 176,688 | 15,919 | 40,960 | disabled |
| `mimo-bench-16k:latest` | 27 | 253,221 | 2,092 | 0 | 197,299 | 11,256 | 16,384 | disabled |

Notes:

- Provider-reported counts come from Ollama `MODEL_USAGE_RECORDED` events emitted by the
  EVO-Code adapter; estimated prompt fields come from EVO-Code's local token estimator and
  are reported separately.
- Reasoning tokens are reported as 0 for these runs because reasoning was disabled for
  thinking-capable models and Qwen3-Coder is non-thinking in this configuration.
- Qwen3-14B had a longer wall-clock total (1,289s) despite fewer requests due to slower
  generation and the 600s BUILD timeout; MiMo had many very fast requests/tool-loop checks.

## 5. Tool call metrics

| Model | Total | Failed | Breakdown |
|---|---|---|---|
| `qwen3-coder-30b-32k:latest` | 30 | 6 | delegate_task 3, read_file 6, write_file 6, shell 9, list_files 1, run_build 1, run_tests 1, git_status 2, git_diff 1 |
| `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M` | 22 | 12 | delegate_task 3, read_file 8, write_file 2, shell 9 |
| `mimo-bench-16k:latest` | 28 | 7 | delegate_task 3, read_file 18, run_tests 6, shell 1 |

## 6. Cleanup verification

For all runs the after-run cleanup gate passed (`cleanup_after.ok = true`): production
OpenCode config hash matched the approved baseline, no stray OpenCode `run` processes, and
Ollama unload gate succeeded; isolated server stopped.

Local workspace/home cleanup:

- Qwen3-14B and MiMo raw records report `workspace_removed: true`, `home_removed: true`.
- Qwen3-Coder driver attempt 4 raw JSON and autonomous attempt 22 raw JSON recorded
  `cleanup_local: false` because the runner computed that field before its final `rmtree`
  (runner ordering bug fixed in the driver script; the autonomous runner retains the same
  ordering). Post-run verification confirms both paths are absent:
  `workspaces/runs/evo_driver_qwen3-coder-30b-32k_latest/workspace`,
  `raw/evo_driver/runs/qwen3-coder-30b-32k_latest/home`,
  `workspaces/runs/evo_qwen3-coder-30b-32k_latest/workspace` and
  `raw/evo/runs/qwen3-coder-30b-32k_latest/home` do not exist. The preserved archives under
  `attempts/qwen3coder_driver_attempt4_workspace/` and
  `attempts/qwen3coder_attempt22_workspace/` are intentional evaluation copies.

## 7. Evidence index

- Raw run/evaluation: `/tmp/evo-llm-benchmark/phase4/raw/evo_driver/`
- Attempt archive: `/tmp/evo-llm-benchmark/phase4/attempts/`
- Traces: `/tmp/evo-llm-benchmark/phase4/traces/evo/`
- Normalized summary: `/tmp/evo-llm-benchmark/phase4/analysis/phase4_summary.json`
- Evaluator reference/template validation: `/tmp/evo-llm-benchmark/phase4/evaluator/`

## 8. Notes and limitations

- One bounded workflow run per model was used under identical configuration; local model
  sampling remains nondeterministic and additional runs are preserved only as historical
  attempts (not counted as PASS unless the full workflow completed).
- The identical three-model matrix used production `delegate_task` calls initiated by the
  harness over HTTP with a real ARCHITECT session and final model turn. In addition,
  Qwen3-Coder-30B completed a fully autonomous single-session ARCHITECT-driven workflow
  (attempt 22) reported in `PHASE4_AGENT_WORKFLOW_REPORT.md` and the final report; it is
  not used to alter the identical matrix comparisons for the other two models.
- MiMo's effective request context was 16,384 tokens in EVO-Code's usage diagnostics;
  Qwen3-Coder was 32,768; Qwen3-14B was 40,960. These effective windows reflect the
  product/model configuration and are not treated as native GGUF context limits.
