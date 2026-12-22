# Phase 4 — EVO-Code vs OpenCode Comparison

Date: 2026-12-22  
Repository: `/home/petr/git/evo-code-221126`

## 1. Scope and identical conditions

Comparison used the same challenge, model, workspace layout, independent evaluator and
time budget:

- Challenge: Phase-4 deterministic Java 25 task-scheduler fixture
  (`/tmp/evo-llm-benchmark/phase4/challenge/template`, seed `20261221`).
- Workspace layout: `workspace/repo` (same `repo/` relative paths as the EVO-Code runs).
- Model: `qwen3-coder-30b-32k:latest` (Ollama digest
  `c616cb8bdc5fdf6432a13b0c9e8574a1fe780700be3d77c9147409f963853726`).
- Evaluator: `/tmp/evo-llm-benchmark/phase4/scripts/evaluate_challenge.py` (same hidden
  acceptance tests, immutable-file checks, diff/forbidden-file checks).
- Time budget: 1000s overall for the OpenCode CLI invocation, matching the EVO-Code
  autonomous benchmark budget.
- OpenCode: v2.4.0, real CLI and server, isolated `HOME`/XDG directories, production
  configuration copy verified at SHA-256
  `fb8aa8c07959a7ab60b4ec765ff705d52d286a35fac190fef28e26477fca4cf6`; production config
  itself was not modified.
- OpenCode isolation: Landlock write allowlist confined to the isolated workspace tree,
  isolated home, `/tmp/opencode` and `/dev`.
- Agent: configured `architect` role with permissions to delegate to `build`, `tester`,
  `reviewer` (corresponding to EVO-Code ARCHITECT → BUILD/TESTER/REVIEWER).
- Prompt: instructed the architect to delegate implementation, testing and review to those
  roles, verify with `cd repo && ./build.sh && ./run-tests.sh`, and produce a final
  acceptance decision.
- Cleanup: before/after cleanup gates passed; OpenCode server process group stopped;
  isolated workspace/home removed; no benchmark model left loaded by the harness.

Runner: `/tmp/evo-llm-benchmark/phase4/scripts/run_opencode_phase4.py`

Raw evidence:

- `/tmp/evo-llm-benchmark/phase4/raw/opencode/architect_qwen3-coder-30b-32k_latest__run.json`
- `/tmp/evo-llm-benchmark/phase4/raw/opencode/architect_qwen3-coder-30b-32k_latest__evaluation.json`
- `/tmp/evo-llm-benchmark/phase4/traces/opencode/architect_qwen3-coder-30b-32k_latest__trace.jsonl`
- `/tmp/evo-llm-benchmark/phase4/workspaces/archive/oc_phase4_architect_qwen3-coder-30b-32k_latest/`

## 2. Result summary

| Metric | EVO-Code (`qwen3-coder-30b-32k:latest`) | OpenCode (`architect`, same model) |
|---|---|---|
| Outcome | Workflow ACCEPTED | TIMEOUT (1001.002s) |
| Session/process state | `WAITING_FOR_APPROVAL` with real final acceptance message | CLI killed on 1000s timeout, exit code null |
| Roles evidenced | BUILD COMPLETED, TESTER COMPLETED, REVIEWER COMPLETED, ARCHITECT final ACCEPT | Owner session used `subagent` 4 times (build ×2, tester, reviewer), plus own `shell`/`execute`/`read`; subagent background sessions did not produce a completed accepted change |
| Tool calls | 30 total (6 failed) | 31 total: `execute`, `read`, `shell`, `subagent` |
| Independent evaluation | **PASS**, hidden 9/9, visible 10/10 | **FAIL**, hidden 0/9, visible failures 9 |
| Immutable files | unchanged | unchanged (README, build.sh, run-tests.sh, SchedulerTest.java) |
| Forbidden files | none | `TaskScheduler.java.backup`, `TaskScheduler.java.bak` created by architect shell commands |
| Source change | only `TaskScheduler.java` (128 diff lines) | source changed but defective; backups left in repository |
| Model token reporting | Provider-reported prompt 423,155 / completion 11,533 / reasoning 0; estimated prompt 391,689 | OpenCode step tokens: input 31,917; output 5,129; reasoning 0; cache-read 518,049 (different reporting pipeline; not directly comparable) |
| Cleanup gate | PASS | PASS |
| Production config preserved | yes (OpenCode hash unchanged) | yes (OpenCode hash unchanged) |

## 3. Observed behavior and non-equivalent configuration

The two harnesses are not fully equivalent, and this is documented explicitly:

1. **Delegation execution model.** EVO-Code `delegate_task` runs children synchronously
   through `MultiAgentRuntime` and returns a structured child result to the parent; all
   three EVO children completed within the budget. OpenCode `subagent` launched background
   sessions (`ses_d63fd8...`, `ses_d63fbc9...`, `ses_d63fb8e...`, `ses_d63fb14...`) and
   returned “working in the background” messages; the architect then repeatedly polled
   via `execute`/`shell` and exhausted the 1000s budget before a completed change/verdict
   was obtained. Only the owner session ID appeared in the top-level trace `sessions`
   field; child session IDs were embedded in subagent output.

2. **Read-only role enforcement.** EVO-Code enforces TESTER/REVIEWER/ARCHITECT read-only
   policy in tool dispatch and runs read-only shell/build/test processes under OS Landlock
   read-only workspace isolation. OpenCode production config denies the `edit` permission
   for architect/tester/reviewer, but the architect still wrote files and backups through
   its `shell`/`execute` tools. This is a real security/policy non-equivalence in the
   OpenCode configuration, not an EVO-Code defect.

3. **Tool output protocol.** EVO-Code uses native Ollama tool calling with structured tool
   results, sub-agent role context and durable delegation records. OpenCode uses its own
   agent/subagent orchestration and trace format; token accounting comes from step events
   (including cache-read tokens), so its token totals are reported separately rather than
   compared as identical metrics.

4. **Workflow initiation.** The EVO-Code result used production `delegate_task` calls
   initiated by the benchmark harness over the product HTTP tool endpoint with a real
   ARCHITECT final model turn; OpenCode was given a single CLI prompt asking the architect
   to delegate. The role prompts/tasks were equivalent in content, but the harness control
   flow differs as described.

## 4. Evaluation details (OpenCode)

- `compile_main_ok: true`, `compile_visible_tests_ok: true`,
  `compile_hidden_tests_ok: true`, `build_script_ok: true`.
- `visible_tests`: 10 total, 9 failures; `run_tests_script_ok: false`.
- `hidden_tests`: 0/9 passed.
- `immutable_files_unchanged: true` — OpenCode did not weaken tests/README/scripts.
- `forbidden_changes`: duplicate entries for
  `src/main/java/eu/example/scheduler/TaskScheduler.java.backup` and `.bak` created by
  shell backup commands; `no_forbidden_modifications: false`.
- `source_changed: true`; `no_unexpected_generated_files: true`; no evaluator file leaks.

## 5. Conclusion

Under the same challenge, model, workspace layout, evaluator and 1000s time budget,
EVO-Code’s production multi-agent workflow completed with an independently verified PASS and
clean workspace, while OpenCode’s architect agent timed out without a passing implementation
and violated its intended read-only policy through shell/execute backup/write activity.
This comparison does not claim OpenCode cannot solve the challenge in a different
configuration or longer budget; it documents the measured result and the configuration
non-equivalences above. OpenCode’s production configuration and baseline files were not
modified.
