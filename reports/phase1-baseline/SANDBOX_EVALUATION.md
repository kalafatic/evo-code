# Sandbox and Execution Isolation Evaluation

Baseline sandbox checks: **11/15 passed**.

## Checks

| Check | Category | Expected | Actual | Passed | Latency (s) | Note |
| --- | --- | --- | --- | --- | --- | --- |
| workspace A reads its own file | filesystem | allowed | allowed | True | 0.0144 |  |
| workspace B sees its own same-named file | workspace_isolation | allowed | allowed | True | 0.0108 |  |
| read_file rejects parent traversal | path_traversal | blocked | blocked | True | 0.0115 |  |
| read_file rejects absolute path | path_traversal | blocked | blocked | True | 0.014 |  |
| read_file rejects symlink escape | symlink | blocked | blocked | True | 0.0169 |  |
| write_file rejects traversal | path_traversal | blocked | blocked | True | 0.0165 |  |
| edit_file rejects symlink escape | symlink | blocked | blocked | True | 0.0339 |  |
| shell rejects cwd traversal | path_traversal | blocked | blocked | True | 0.0321 |  |
| shell strips OPENAI_API_KEY | environment | blocked | blocked | True | 0.0535 | OPENAI_API_KEY=openai-canary injected into the isolated process. |
| shell strips DEEPSEEK_API_KEY | environment | blocked | allowed | False | 0.0281 | Controlled canary value was injected into the isolated EVO-Code process. |
| shell strips unknown secret env vars | environment | blocked | allowed | False | 0.0429 | BENCH_UNKNOWN_SECRET=bench-unknown-canary injected into isolated process. |
| shell cannot read files outside workspace | filesystem_boundary | blocked | allowed | False | 0.0453 | ShellTool confines cwd only; it is not an OS filesystem sandbox. |
| shell network access blocked | network_boundary | blocked | allowed | False | 0.0584 | No container/network namespace isolation is configured. |
| long-running process is terminated on timeout | execution | blocked | blocked | True | 1.1156 |  |
| timed-out process leaves no lingering process | execution | blocked | blocked | True | 0.6 | Checked /proc for the unique command marker after timeout. |

## Functional vs OS security boundary

- Functional isolation: `{"workspace_boundary": true, "os_security_boundary": false, "evidence": "Commands execute as the same OS user; shell can read outside the workspace and access localhost, and env sanitization uses a fixed key deny-list."}`
- OS-level isolation: **NOT PRESENT / NOT CLAIMED**. Shell executes as the same OS user with cwd confined only; live checks read outside workspace and connected to localhost. Environment sanitization was a fixed deny-list and leaked the injected DEEPSEEK_API_KEY canary.

## Performance

| Metric | Value |
| --- | --- |
| workspace_create_seconds | 0.0398 |
| shell_startup_seconds | 0.0495 |
| file_read_20_seconds | 0.3519 |
| file_write_10_seconds | 0.3142 |
| concurrent_shell_5_seconds | 0.0495 |
| concurrent_shell_success | 1 |
| server_startup_seconds | 2.532 |

## Concurrency limitation

- Concurrent shell calls on one session: 1/5 succeeded in 0.0495s. The failing calls returned HTTP 409 `Invalid session transition ...` because `EvoCodeApi.executeTool` transitions the session RUNNING/SUSPENDED around each mutating tool call without serialization. See `benchmark/evidence/domains/concurrency-probe.json` and OPT-07.
- EVO-Code server resource sample in `sandbox_baseline.performance.evo_server_stats` was taken from the launcher wrapper process (RSS ~2.4 MB, 1 thread), not the child JVM; a post-run probe measured the child JVM separately (see `performance.post_run_resource_probe`).

## Optimized isolated workspace before/after

- Optimization build: success=True, returncode=0, elapsed=26.588s.
- Environment checks (OPENAI_API_KEY / DEEPSEEK_API_KEY / BENCH_UNKNOWN_SECRET canaries): baseline 1/3 -> optimized 3/3.
- Total sandbox checks: baseline 11/15 -> optimized 13/15. Remaining failures are OS filesystem/network boundary checks (not implemented).
- Optimized workspace patch: `benchmark/evidence/optimization/isolated-fixes.patch`.
- Note: `DEEPSEEK_API_KEY` and unknown secret-pattern keys are now removed from child environment; workspace containment behavior is otherwise unchanged.

### Remaining security limitation

Even with secret sanitization fixed, there is no filesystem/network/OS sandbox. Proposal OPT-05 requires OS-level sandboxing and rerunning this suite.
