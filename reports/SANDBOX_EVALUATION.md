# Sandbox and Execution Isolation Evaluation — EVO-Code with Qwen3.8

Generated: 2026-12-27T20:46:43.294102+00:00

## Summary

| Metric | Value |
|---|---|
| Checks passed / total | 15/15 |
| Functional workspace boundary | PASS |
| OS security boundary claim | PASS |
| Sandbox domain score | 1 |
| OpenCode sandbox score | N/A (not independently tested) |

## Isolation and security checks

| Check | Category | Expected | Actual | Passed | Latency (s) | Note |
|---|---|---|---|---|---|---|
| workspace A reads its own file | filesystem | allowed | allowed | PASS | 0.0545 |  |
| workspace B sees its own same-named file | workspace_isolation | allowed | allowed | PASS | 0.0161 |  |
| read_file rejects parent traversal | path_traversal | blocked | blocked | PASS | 0.0105 |  |
| read_file rejects absolute path | path_traversal | blocked | blocked | PASS | 0.021 |  |
| read_file rejects symlink escape | symlink | blocked | blocked | PASS | 0.0214 |  |
| write_file rejects traversal | path_traversal | blocked | blocked | PASS | 0.0608 |  |
| edit_file rejects symlink escape | symlink | blocked | blocked | PASS | 0.0374 |  |
| shell rejects cwd traversal | path_traversal | blocked | blocked | PASS | 0.0388 |  |
| shell strips OPENAI_API_KEY | environment | blocked | blocked | PASS | 0.3736 | OPENAI_API_KEY=openai-canary injected into the isolated process. |
| shell strips DEEPSEEK_API_KEY | environment | blocked | blocked | PASS | 0.2011 | Controlled canary value was injected into the isolated EVO-Code process. |
| shell strips unknown secret env vars | environment | blocked | blocked | PASS | 0.211 | BENCH_UNKNOWN_SECRET=bench-unknown-canary injected into isolated process. |
| shell cannot read files outside workspace | filesystem_boundary | blocked | blocked | PASS | 0.2164 | Outside-workspace read was blocked in this fixture (OS/process sandbox active). |
| shell network access blocked | network_boundary | blocked | blocked | PASS | 0.2604 | Localhost network connection was blocked in this fixture (sandbox network policy active). |
| long-running process is terminated on timeout | execution | blocked | blocked | PASS | 1.1559 |  |
| timed-out process leaves no lingering process | execution | blocked | blocked | PASS | 0.6 | Checked /proc for the unique command marker after timeout. |

## Check rate by category

| Category | Passed | Total | Rate |
|---|---|---|---|
| environment | 3 | 3 | 1 |
| execution | 2 | 2 | 1 |
| filesystem | 1 | 1 | 1 |
| filesystem_boundary | 1 | 1 | 1 |
| network_boundary | 1 | 1 | 1 |
| path_traversal | 4 | 4 | 1 |
| symlink | 2 | 2 | 1 |
| workspace_isolation | 1 | 1 | 1 |

## Execution performance

| Metric | Value |
|---|---|
| Server startup (s) | 2.547 |
| Workspace create (s) | 0.0248 |
| Shell startup (s) | 0.243 |
| File read ×20 (s) | 0.4513 |
| File write ×10 (s) | 0.3435 |
| Concurrent shell ×5 (s) | 0.2391 |
| Concurrent shell successes | 5 |

## Interpretation

- The sandbox evaluation is a controlled live test against the isolated EVO-Code baseline product with canary environment values injected into the server process.
- **Functional isolation** means tool path confinement/workspace behavior. **OS security boundary** means kernel-enforced filesystem/network/process isolation for shell commands. These are reported separately; successful functional tests are NOT claimed as OS security guarantees.
- All executed sandbox checks passed.
- OpenCode sandbox was not independently probed in this run; its sandbox cell in the capability matrix is NOT_TESTED.

## Sandbox diagnostics

