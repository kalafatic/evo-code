# Phase 4 — Deterministic Java Engineering Challenge

## 1. Purpose

A small but realistic Java 25 library challenge for dependency-aware task scheduling. The
initial fixture compiles and exposes the public API but deliberately contains defects
across validation, cycle detection, deterministic ordering, retry boundaries, failure
propagation, cancellation and per-execution state isolation.

- Fixture repository: `/tmp/evo-llm-benchmark/phase4/challenge/template`
- Preparation script (fixed seed `20261221`): `/tmp/evo-llm-benchmark/phase4/scripts/prepare_challenge.py`
- Independent hidden acceptance test: `/tmp/evo-llm-benchmark/phase4/evaluator/Phase4HiddenAcceptanceTest.java`
- Evaluator: `/tmp/evo-llm-benchmark/phase4/scripts/evaluate_challenge.py`
- Reference validation only: `/tmp/evo-llm-benchmark/phase4/evaluator/ReferenceTaskScheduler.java`
  (never copied into agent workspaces; used only to validate fixture/evaluator)

The agent workspace contains no hidden test and no seeded defect list or expected
implementation. Visible requirements are in `README.md` and visible tests in
`SchedulerTest.java`; the agent must inspect and fix production code.

## 2. Challenge structure

```text
repo/
  README.md
  build.sh
  run-tests.sh
  src/main/java/eu/example/scheduler/
    Task.java
    TaskAction.java
    TaskOutcome.java
    SchedulerResult.java
    TaskScheduler.java          # defective fixture implementation
  src/test/java/eu/example/scheduler/
    SchedulerTest.java          # visible unit/integration/boundary tests (10 tests)
```

`build.sh` compiles production sources with Java 25 to a temporary directory.
`run-tests.sh` compiles production + visible tests to a temporary directory, runs JUnit 4
and exits non-zero on failure. Neither script writes to the workspace, so read-only
TESTER/REVIEWER roles can execute them under OS read-only workspace isolation (private
sandbox temp remains writable).

### Seeded defect families (not disclosed to agents)

- Validation: duplicate task ids overwritten; unknown dependency accepted; cycle detection
  doesn't detect back edges.
- Ordering: ready queue uses reverse comparator (wrong deterministic lexicographic order).
- Retry: attempts loop uses `maxRetries` instead of `1 + maxRetries`.
- Failure propagation: dependents of failed tasks are not marked `BLOCKED` (and were queued
  using the seeded graph edge relaxation behavior).
- Cancellation/state: scheduler state not reset between executions; cancellation checked
  after attempt increment; remaining tasks not correctly classified in all cases.

## 3. Visible and independent tests

Visible tests cover deterministic independent order, dependency order, cycle rejection
before execution, unknown dependency and duplicate id rejection, argument validation,
failure propagation/blocking with independent continuation, retry boundary `1+maxRetries`,
cancellation during failed attempts and remaining-task cancellation, and state/cancellation
reset between executions.

Independent hidden acceptance tests (package `eu.example.scheduler`,
`Phase4HiddenAcceptanceTest.java`) cover nine categories:

1. diamond deterministic order and complete outcomes;
2. transitive/self cycle rejection with no action executed;
3. all validation boundaries before any action;
4. retry exhaustion and transient recovery;
5. failure propagation and independent continuation;
6. cancellation stopping retries, idempotence and next-run reset;
7. execution independence and repeated-run determinism;
8. runtime exception retry and output reporting;
9. independent scheduler instances do not share state.

The evaluator independently recompiles sources with `javac --release 25`, compiles/runs
visible and hidden tests in a disposable copy, checks immutable files
(`README.md`, `build.sh`, `run-tests.sh`, `SchedulerTest.java`) by SHA-256, rejects
unexpected generated files / `.class` files / changes outside `src/main/java` and
`src/test/java`, captures the source diff, and marks PASS only when every check passes.

## 4. Fixture validation

Re-validated against the final template/manifest on 2026-12-22:

- Initial template (`evaluator/template_validation.json`): compiles; visible tests have
  9 failures out of 10; hidden 0/9; acceptance `FAIL`; immutable files unchanged and no
  source change (expected defective baseline).
- Reference implementation (`evaluator/ref_validation.json`, evaluator-only validation
  copy, never copied into agent workspaces): `acceptance=PASS`, hidden 9/9, visible 10/10,
  Java 25 compile OK, build/run scripts OK, immutable files unchanged, source changed,
  forbidden changes none.
- Manifest (`evaluator/manifest.json`): seed `20261221`; immutable SHA-256 entries for
  `README.md`, `build.sh`, `run-tests.sh` and `SchedulerTest.java` matched the template.
- Prepared deterministically with `python3 /tmp/evo-llm-benchmark/phase4/scripts/prepare_challenge.py`
  (fixed seed `20261221`).

## 5. Reproduction

```bash
cd /tmp/evo-llm-benchmark/phase4
python3 scripts/prepare_challenge.py
# verify fixture compiles and tests fail:
./challenge/template/build.sh
./challenge/template/run-tests.sh   # expected non-zero in defective fixture

# evaluate any agent workspace:
python3 scripts/evaluate_challenge.py <workspace> <out.json>
```

Raw evaluator output, source diffs and challenge runs are preserved under
`/tmp/evo-llm-benchmark/phase4/raw/`.
