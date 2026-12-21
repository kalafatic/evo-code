# EVO-Code Phase-2 — Evidence-Based Defect Remediation Summary

Generated: 2026-12-21T15:42:07.137362+00:00
Selected model: **MIMO (MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0)** (`mimo-bench-16k:latest`, Ollama, 16K context)
Backend endpoint: `http://127.0.0.1:11436` (dedicated local Ollama instance serving the same MIMO GGUF/model directory; shared primary Ollama port 11434 was externally contended).

## Overall scores (same model/backend/scoring criteria as Phase 1)

| System | Weighted score | Coverage |
| --- | --- | --- |
| Baseline EVO-Code | 0.496 | 100% |
| Optimized EVO-Code | 0.954 | 100% |
| OpenCode reference | 0.779 | 70% |

**Optimized vs baseline delta: 0.458**

## Domain score changes

| Domain | Weight | Baseline EVO | Optimized EVO | OpenCode |
| --- | --- | --- | --- | --- |
| programming_correctness | 20% | 0.333 | 1 | 0.778 |
| architecture | 15% | 0.4 | 0.9 | N/A |
| tools | 15% | 1 | 1 | 0.975 |
| sandbox_execution | 15% | 0.68 | 1 | N/A |
| testing | 15% | 0 | 1 | 0.867 |
| autonomous_engineering | 10% | 0.175 | 0.7 | 0.75 |
| performance_efficiency | 10% | 1 | 0.99 | 0.386 |

## Remediation before/after (measured)

| ID | Finding | Baseline | Optimized | Status |
| --- | --- | --- | --- | --- |
| R1 | ARCH-01 environment secret sanitization | 1/3 env canaries blocked; DEEPSEEK_API_KEY + BENCH_UNKNOWN_SECRET leaked | 3/3 env canaries blocked (regex/pattern + explicit DEEPSEEK key) | IMPLEMENTED_VERIFIED |
| R2 | ARCH-02 DeterministicVerifier retry semantics | focused baseline tests: 6 run / 1 failure (failed-then-passed retry returned FAIL); baseline bugfix API states ['FAILED', 'WAITING_FOR_APPROVAL'] | focused optimized tests: 6/6 passed; latest per (repo,kind,command) wins; optimized bugfix API states ['WAITING_FOR_APPROVAL'], acceptance rate 1.0 | IMPLEMENTED_VERIFIED |
| R3 | ARCH-05 strict MIMO tool-call protocol parsing | XML/hybrid MIMO tool calls -> protocol errors / ignored actions; protocol success rate 0.4167 | XML <tool_call>/<function=...> parameters+JSON, hybrid JSON+XML trailer, multiple calls; validated/bounded; protocol success rate 1.0 | IMPLEMENTED_VERIFIED |
| R4 | ARCH-03 ENR MIMO hybrid architecture compatibility | production ENR stale process threw NoClassDefFoundError for MIMO; isolated fresh ENR + EVO-Code EnrProvider completed MIMO request | ENR source/jars verified compatible in fresh isolated runtime; production ENR restart is an external deployment action (not performed) | VERIFIED_EXTERNAL_RUNTIME_ACTION_REQUIRED |
| R5 | ARCH-04 token-aware context budgeting | fixed 40 messages/2000 chars/256KiB tool cap; no token accounting; baseline token telemetry NOT_AVAILABLE | model context window from Ollama num_ctx metadata; prompt/output budget; message fitting; bounded tool outputs; MODEL_USAGE_RECORDED telemetry (12 runs) | IMPLEMENTED_VERIFIED |
| R6 | ARCH-07/CONC session transition concurrency race | 1/5 concurrent shell calls; HTTP 409 state race | 5/5 concurrent shell calls; per-session mutation lock (SessionService.withSessionLock) + SQLite/InMemory impl | IMPLEMENTED_VERIFIED |
| R7 | ARCH-06 OS-level sandbox isolation | 11/15 sandbox checks; outside file read + TCP localhost allowed; no OS boundary | 15/15 sandbox checks; Linux Landlock ABI>=4 filesystem+TCP isolation via SandboxLauncher; application path checks retained | IMPLEMENTED_VERIFIED_LINUX_LANDLOCK |

## Programming success (3 repetitions per task per system)

| System | Task | Runs | Accepted | Rate | Mean time (s) |
| --- | --- | --- | --- | --- | --- |
| Baseline EVO | java-bugfix | 3 | 3 | 1 | 30.615 |
| Baseline EVO | java-feature | 3 | 0 | 0 | 14.436 |
| Baseline EVO | java-multimodule | 3 | 0 | 0 | 33.894 |
| Baseline EVO | java-testgen | 3 | 0 | 0 | 25.159 |
| Optimized EVO | java-bugfix | 3 | 3 | 1 | 31.826 |
| Optimized EVO | java-feature | 3 | 3 | 1 | 24.78 |
| Optimized EVO | java-multimodule | 3 | 3 | 1 | 46.533 |
| Optimized EVO | java-testgen | 3 | 3 | 1 | 53.88 |
| OpenCode | java-bugfix | 3 | 3 | 1 | 53.267 |
| OpenCode | java-feature | 3 | 3 | 1 | 77.188 |
| OpenCode | java-multimodule | 3 | 1 | 0.333 | 217.933 |
| OpenCode | java-testgen | 3 | 2 | 0.667 | 247.779 |

## Tool-call protocol robustness

| System | Runs | Protocol error runs | Non-JSON/non-tool output runs | Protocol success rate | Accepted runs |
| --- | --- | --- | --- | --- | --- |
| Baseline EVO | 12 | 7 | 9 | 0.417 | 3 |
| Optimized EVO | 12 | 0 | 9 | 1 | 12 |
| OpenCode | 12 | 3 | 0 | 0.75 | 9 |

## Sandbox / OS isolation

- Baseline checks: **11/15**; optimized checks: **15/15**.
- Environment canaries: baseline 1/3 -> optimized 3/3; OS filesystem boundary and network boundary now blocked by Landlock.
- Concurrent 5-shell success: baseline **1/5** -> optimized **5/5**.

## Context efficiency

- Optimized EVO token telemetry runs: **12**; prompt tokens reported **622085**, completion tokens **16872**.
- Prompt budget: **(context window 16384 tokens; max prompt 11264; max output 4096)**.
- Message trims: dropped **2**, truncated **1**. Baseline token telemetry is NOT_AVAILABLE (no usage events).

## Remaining defects / limitations

- **Programming task not accepted: java-feature (p2-baseline-evo-code-java-feature-r1)** (Baseline EVO-Code): acceptance=false; api=FAILED; protocol_error=True; error=
- **Programming task not accepted: java-feature (p2-baseline-evo-code-java-feature-r2)** (Baseline EVO-Code): acceptance=false; api=FAILED; protocol_error=True; error=
- **Programming task not accepted: java-feature (p2-baseline-evo-code-java-feature-r3)** (Baseline EVO-Code): acceptance=false; api=FAILED; protocol_error=True; error=
- **Programming task not accepted: java-multimodule (p2-baseline-evo-code-java-multimodule-r1)** (Baseline EVO-Code): acceptance=false; api=FAILED; protocol_error=True; error=
- **Programming task not accepted: java-multimodule (p2-baseline-evo-code-java-multimodule-r2)** (Baseline EVO-Code): acceptance=false; api=FAILED; protocol_error=False; error=
- **Programming task not accepted: java-multimodule (p2-baseline-evo-code-java-multimodule-r3)** (Baseline EVO-Code): acceptance=false; api=FAILED; protocol_error=False; error=
- **Programming task not accepted: java-testgen (p2-baseline-evo-code-java-testgen-r1)** (Baseline EVO-Code): acceptance=false; api=FAILED; protocol_error=True; error=
- **Programming task not accepted: java-testgen (p2-baseline-evo-code-java-testgen-r2)** (Baseline EVO-Code): acceptance=false; api=FAILED; protocol_error=True; error=
- **Programming task not accepted: java-testgen (p2-baseline-evo-code-java-testgen-r3)** (Baseline EVO-Code): acceptance=false; api=FAILED; protocol_error=True; error=
- **Reference task not accepted: java-multimodule (p2-opencode-java-multimodule-r2)** (OpenCode reference): acceptance=false; rc=124; elapsed=360.033s; error=
- **Reference task not accepted: java-multimodule (p2-opencode-java-multimodule-r3)** (OpenCode reference): acceptance=false; rc=1; elapsed=167.159s; error={'type': 'compaction.failed', 'message': 'Compaction summary reached the output token limit'}
- **Reference task not accepted: java-testgen (p2-opencode-java-testgen-r3)** (OpenCode reference): acceptance=false; rc=124; elapsed=360.017s; error={'type': 'provider.invalid-output', 'message': 'OpenAI Chat stream ended without finish_reason', 'status': 200}
- **Change-producing sessions still stop at WAITING_FOR_APPROVAL** (Optimized EVO-Code): 12 optimized EVO-Code sessions await human approval; API COMPLETED requires explicit review approval (OPT-09 not implemented).
- **Production ENR service process remains stale** (Environment / ENR): Fresh isolated ENR runtime using current jars completed MIMO via EVO-Code EnrProvider; production 28780 process started before current jar build and was not restarted (external runtime action required).
- **Landlock sandbox scope and portability boundaries** (OS sandbox): Linux Landlock ABI>=4 required; read-only system paths and Maven repository are allowed for builds; TCP bind/connect denied (Landlock network rights; UDP not restricted by Landlock). Helper JVM adds shell-startup overhead measured below.
- **Independent LLM evaluator can still return non-JSON output** (Evaluator): EvaluationEngine remains strict-verdict JSON; malformed evaluator output yields INCONCLUSIVE and falls back to deterministic verification.
- **No best-available competitor comparison** (Reference systems): Aider not benchmarked; Claude Code and Codex CLIs unavailable; OpenCode architecture/sandbox not independently audited.
