# Testing Results — EVO-Code vs OpenCode with Qwen3.8

Generated: 2026-12-27T20:46:43.294102+00:00

## Evaluation design

Testing is evaluated independently through: (1) test generation on an unchanged production class; (2) mutation detection using three injected production mutants; (3) existing-test preservation in bugfix; (4) multi-module test verification in the multi-module task. Code coverage is NOT used as a substitute for test quality.

## Results

| Metric | EVO-Code | OpenCode |
|---|---|---|
| Testgen runs | 1 | 1 |
| Testgen Maven passed | PASS | PASS |
| Tests added (testgen) | 24 | 7 |
| Production source unchanged | PASS | PASS |
| Mutants detected / total | 3/3 | 3/3 |
| Mutation detection rate | 1 | 1 |
| Testgen quality score | 1 | 1 |
| Tests added across tasks | 44 | 26 |
| Feature/multimodule success | 2/2 | 2/2 |
| Testing domain score | 1 | 1 |

## Test scenario coverage

| Scenario | Status | Evidence |
|---|---|---|
| Failing test → identify root cause | EXECUTED | java-bugfix runs |
| Code without tests → create meaningful coverage | EXECUTED | java-testgen runs + mutation detection |
| Fix implementation without weakening assertions | EXECUTED | visible_tests_unchanged in bugfix acceptance |
| Detect regression introduced by a change | PARTIAL | mutation injection detects assert strength |
| Distinguish environmental failure from implementation defect | NOT_TESTED | no dedicated environmental-failure fixture executed |
| Verify a multi-module change | EXECUTED | java-multimodule task |

## Interpretation

- Mutation detection measures whether generated tests reject plausible production bugs; zero tests added cannot earn coverage credit.
- Failed or timed-out runs are preserved; unexecuted scenarios are explicitly marked NOT_TESTED.
- Harness timeout with independently accepted workspace: qwen38-opencode-java-testgen-r1 (rc=124) — preserved as a timeout in diagnostics; acceptance/mutation evidence is independently recorded.
