# Testing Capability Results

| System | Testgen tests added | Maven pass | Maven tests run | Production unchanged | Mutants detected | Mutation detection rate | Quality score | Tests added across tasks | Testing score |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| evo-code | 0 | True | None | True | 0 | 0 | 0.6 | 0 | 0 |
| opencode | 9 | True | 9 | True | 3 | 1 | 1 | 23 | 1 |

Mutation mutants tested: rejects 100% discount boundary, wrong rounding, accepts negative price. Detection requires the agent-added tests to fail against the mutated implementation.

Testing score = 0.4 × (Maven pass on unchanged implementation AND production unchanged AND tests-added>0) + 0.4 × mutation detection rate + 0.2 × min(1, tests-added/6). EVO-Code testgen Maven passed vacuously with 0 tests run and added 0 tests; its quality score 0.6 from the low-level raw formula only reflects that vacuous Maven success and unchanged production, not test coverage.

Hidden acceptance tests for bugfix/feature/multi-module and Maven test results are in `PROGRAMMING_RESULTS.md` and `raw-results.json`. `java-testgen` Maven results were re-verified on the preserved workspace after the run because the evaluator's `maven_tests_on_correct_impl` key was not mapped initially; see `benchmark/evidence/domains/testgen-maven-reevaluation.json`.
