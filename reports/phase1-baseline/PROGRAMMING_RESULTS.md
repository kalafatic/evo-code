# Programming Results

All programming runs use the same MIMO model via Ollama (`mimo-bench-16k:latest`), isolated fixture copies, hidden independent acceptance checks and offline Maven tests. Bugfix task executed 3 repetitions; feature/multi-module/testgen 1 repetition.

| Agent | Task | Runs | Accepted | Acceptance rate | API COMPLETED | Awaiting approval | API states | Mean time (s) | Mean tool calls | Mean tokens |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| evo-code | java-bugfix | 3 | 3 | 1 | 0 | 1 | FAILED, WAITING_FOR_APPROVAL | 16.757 | 4.667 | N/A |
| evo-code | java-feature | 1 | 0 | 0 | 0 | 0 | FAILED | 19.124 | 4 | N/A |
| evo-code | java-multimodule | 1 | 0 | 0 | 1 | 0 | COMPLETED | 17.103 | 0 | N/A |
| evo-code | java-testgen | 1 | 0 | 0 | 0 | 0 | FAILED | 7.032 | 4 | N/A |
| opencode | java-bugfix | 3 | 3 | 1 | 3 | 0 | rc=0 | 48.708 | 12 | 114141.333 |
| opencode | java-feature | 1 | 1 | 1 | 1 | 0 | rc=0 | 124.482 | 24 | 220361 |
| opencode | java-multimodule | 1 | 1 | 1 | 1 | 0 | rc=0 | 165.792 | 26 | 235322 |
| opencode | java-testgen | 1 | 1 | 1 | 1 | 0 | rc=0 | 167.076 | 26 | 263738 |

## Per-run evidence

| Agent | Task | Run | Acceptance | API state | Time (s) | Tools | Tests added | Mutation detection | Changes |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| evo-code | java-bugfix | evo-code-java-bugfix-r1 | PASS | WAITING_FOR_APPROVAL | 20.102 | 4 | None | N/A | {"added_files": [], "added_lines": 1, "file_changes": 1, "modified_files": ["src/main/java/bench/NumberUtils.java"], "removed_files": [], "removed_lines": 1} |
| opencode | java-bugfix | opencode-java-bugfix-r1 | PASS | rc=0 | 43.006 | 10 | None | N/A | {"added_files": [], "added_lines": 1, "file_changes": 1, "modified_files": ["src/main/java/bench/NumberUtils.java"], "removed_files": [], "removed_lines": 1} |
| evo-code | java-bugfix | evo-code-java-bugfix-r2 | PASS | FAILED | 15.081 | 5 | None | N/A | {"added_files": [], "added_lines": 1, "file_changes": 1, "modified_files": ["src/main/java/bench/NumberUtils.java"], "removed_files": [], "removed_lines": 1} |
| opencode | java-bugfix | opencode-java-bugfix-r2 | PASS | rc=0 | 48.057 | 13 | None | N/A | {"added_files": [], "added_lines": 1, "file_changes": 1, "modified_files": ["src/main/java/bench/NumberUtils.java"], "removed_files": [], "removed_lines": 1} |
| evo-code | java-bugfix | evo-code-java-bugfix-r3 | PASS | FAILED | 15.088 | 5 | None | N/A | {"added_files": [], "added_lines": 1, "file_changes": 1, "modified_files": ["src/main/java/bench/NumberUtils.java"], "removed_files": [], "removed_lines": 1} |
| opencode | java-bugfix | opencode-java-bugfix-r3 | PASS | rc=0 | 55.061 | 13 | None | N/A | {"added_files": [], "added_lines": 1, "file_changes": 1, "modified_files": ["src/main/java/bench/NumberUtils.java"], "removed_files": [], "removed_lines": 1} |
| evo-code | java-feature | evo-code-java-feature-r1 | FAIL | FAILED | 19.124 | 4 | 0 | N/A | {"added_files": [], "added_lines": 0, "file_changes": 0, "modified_files": [], "removed_files": [], "removed_lines": 0} |
| opencode | java-feature | opencode-java-feature-r1 | PASS | rc=0 | 124.482 | 24 | 7 | N/A | {"added_files": ["src/test/java/bench/TextUtilsTest.java"], "added_lines": 73, "file_changes": 2, "modified_files": ["src/main/java/bench/TextUtils.java"], "removed_files": [], "removed_lines": 1} |
| evo-code | java-multimodule | evo-code-java-multimodule-r1 | FAIL | COMPLETED | 17.103 | 0 | 0 | N/A | {"added_files": [], "added_lines": 0, "file_changes": 0, "modified_files": [], "removed_files": [], "removed_lines": 0} |
| opencode | java-multimodule | opencode-java-multimodule-r1 | PASS | rc=0 | 165.792 | 26 | 7 | N/A | {"added_files": ["app/src/test/java/bench/app/ReceiptTest.java", "core/src/test/java/bench/core/MoneyTest.java"], "added_lines": 59, "file_changes": 3, "modified_files": ["core/src/main/java/bench/core/Money.java"], "removed_files": [], "removed_lines": 1} |
| evo-code | java-testgen | evo-code-java-testgen-r1 | FAIL | FAILED | 7.032 | 4 | 0 | 0 | {} |
| opencode | java-testgen | opencode-java-testgen-r1 | PASS | rc=0 | 167.076 | 26 | 9 | 1 | {} |

## Notes

- Correctness is judged by hidden independent acceptance and Maven test execution, not agent self-report.
- EVO-Code task runs that produce a change set transition to WAITING_FOR_APPROVAL after execution/evaluation; they require human review approval before API COMPLETED. This is recorded separately from acceptance and is a deliberate human-control gate.
- The deterministic-verifier retry defect is independently proven with focused tests in the isolated workspace (see OPT-02); EVO-Code baseline and optimized live task runs are reported as measured, not assumed.
- OpenCode tokens are from `step_finish.tokens`; EVO-Code session API exposes no token usage (marked N/A, not zero).
- OpenCode runs killed by the harness timeout are marked timed_out/rc=124; acceptance is still evaluated on the workspace state at timeout and reported separately.
