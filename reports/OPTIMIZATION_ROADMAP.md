# Optimization Roadmap — EVO-Code / Qwen3.8

Generated: 2026-12-27T20:46:43.294102+00:00

Sequence: baseline → diagnostics → root cause → isolated optimization → regression → measured before/after. Production repository was not modified.

## OPT-01 — HIGH — IMPLEMENTED_ISOLATED_MEASURED

**Problem:** OllamaProvider ignores explicit context configuration and budgets against native context metadata even when the Ollama server uses a smaller default context.

**Evidence:** Context experiment: qwen3.8:latest evaluated 2050 prompt tokens vs aliases; isolated fix reports context 16384 and sends num_ctx=None (before reported 262144, request num_ctx=None).

**Affected component:** `plugins/eu.kalafatic.evocode.config/.../OllamaProvider.java`

**Root cause:** OllamaProvider listModels() reads model native context when the tag has no num_ctx; writeValue/complete/stream never send options.num_ctx, so EVO-Code ContextBudget and Ollama's actual context can disagree.

**Proposed solution:** Support explicit runtime configuration keys num_ctx/numCtx/contextLength: report that value as effective context in listModels and send options.num_ctx on every /api/chat request (both blocking and streaming).

**Expected benefit:** Predictable context budgeting for Qwen3.8 across tags and servers; prevents silent long-prompt truncation without requiring a model alias.

**Risk:** Low/medium — only applies when runtime configuration explicitly sets a context value; default behavior unchanged.

**Required regression tests:** {'success': True, 'returncode': 0, 'elapsed_seconds': 26.75, 'summary': {'tests_run': 25, 'failures': 0, 'errors': 0, 'skipped': 0}, 'log': '/home/petr/git/evo-code-221126/benchmark/evidence/qwen38/optimization/focused-tests.log'}

**Verification criteria:** Configured end-to-end run reports configured context, sends num_ctx, evaluates full prompt and succeeds; regression tests pass.

**Measured before:** reported_context=262144, request_num_ctx=not sent, long_task_success=False, prompt_tokens=None

**Measured after:** reported_context=16384, request_num_ctx=16384, long_task_success=True, prompt_tokens=9480

**Isolated patch:** `/home/petr/git/evo-code-221126/benchmark/evidence/qwen38/optimization/isolated-fixes.patch`

## OPT-01A — HIGH — IMPLEMENTED_ISOLATED_MEASURED

**Problem:** EvaluationEngine sends only a system message; Qwen3.8 Ollama chat renderer rejects the request with HTTP 500 'no user query found in messages', making independent evaluation inconclusive.

**Evidence:** Baseline run qwen38-evo-code-java-bugfix-r1: 'LLM evaluation unavailable: Provider returned HTTP 500: {"error":"no user query found in messages"}'. Source: EvaluationEngine.evaluateWith uses List.of(ChatMessage.system(prompt)) only. Optimized isolated runtime run persisted EVALUATION_COMPLETED verdict PASS=True; decision=PASS: The file context-proof.txt was created at the workspace root with exactly the content 'CONTEXT-OK-7391' and no trailing newline (confirmed by the diff showing '\ No newline at end of file'). The change is minimal (….

**Affected component:** `plugins/eu.kalafatic.evocode.harness/.../EvaluationEngine.java`

**Root cause:** The Qwen3.8 chat template requires at least one user-role message; a system-only evaluation request is invalid for this model.

**Proposed solution:** Send the evidence/instructions as the system message and append a bounded user-role evaluation request so Qwen3.8 accepts the request; keep evaluation result parsing unchanged.

**Expected benefit:** Independent model verification becomes usable with Qwen3.8 instead of always degrading to deterministic-only/INCONCLUSIVE.

**Risk:** Low — one extra short user message; deterministic verification remains the authority.

**Required regression tests:** {'success': True, 'returncode': 0, 'elapsed_seconds': 26.75, 'summary': {'tests_run': 25, 'failures': 0, 'errors': 0, 'skipped': 0}, 'log': '/home/petr/git/evo-code-221126/benchmark/evidence/qwen38/optimization/focused-tests.log'}

**Verification criteria:** Optimized run persists EVALUATION_COMPLETED PASS without 'no user query found in messages'; acceptance retained.

**Measured before:** Baseline environment run: evaluation request rejected with HTTP 500 no user query; LLM evaluation unavailable/INCONCLUSIVE.

**Measured after:** Optimized isolated runtime: EVALUATION_COMPLETED verdict PASS=True; evaluation decision recorded; acceptance=true; focused regression tests 25/25.

**Isolated patch:** `/home/petr/git/evo-code-221126/benchmark/evidence/qwen38/optimization/isolated-fixes.patch`

## OPT-02 — HIGH — MEASURED_CONFIGURATION

**Problem:** Qwen3.8 reasoning mode changes correctness/latency trade-off for EVO-Code coding tasks.

**Evidence:** default: acceptance=True, state=WAITING_FOR_APPROVAL, elapsed=183.934s, tools=11; disabled: acceptance=True, state=FAILED, elapsed=162.699s, tools=10

**Affected component:** `Runtime configuration reasoning / OllamaProvider think parameter`

**Root cause:** Qwen3.8 defaults to medium reasoning; disabling or reducing reasoning changes tool-call planning and token budget consumption.

**Proposed solution:** Keep default medium reasoning for correctness-critical coding tasks; only disable reasoning for latency/simple operations after verifying acceptance.

**Expected benefit:** Avoid quality regressions while allowing faster runs for configured workloads.

**Risk:** Disabling reasoning can reduce task correctness (measured).

**Required regression tests:** Repeat reasoning configuration runs across tasks.

**Verification criteria:** Chosen configuration preserves acceptance and meets latency target.

**Measured before:** default: acceptance=True, state=WAITING_FOR_APPROVAL, elapsed=183.934s, tools=11

**Measured after:** disabled: acceptance=True, state=FAILED, elapsed=162.699s, tools=10

## OPT-03 — HIGH — MEASURED_CONFIGURATION

**Problem:** Inference backend performance for Qwen3.8 differs dramatically; default ENR native routing is not optimal for this 27B dense model.

**Evidence:** Same blob: Ollama warm median 4.066s / 14.61 tok/s; llama.cpp 11.143s / 4.83 tok/s; ENR native 14.031s / 0.7 tok/s. Tool-calling valid: Ollama=True, llama.cpp=True, ENR=False.

**Affected component:** `Runtime selection / provider routing (EVO-Code runtimes.json; ENR native hybrid)`

**Root cause:** ENR hybrid[cuda+cpu] execution for qwen35 Q4_K_M is much slower than specialized llama.cpp/Ollama runners.

**Proposed solution:** For Qwen3.8 agent work select the fastest functionally verified backend (Ollama or llama.cpp); reserve ENR native for workloads where its features outweigh throughput or after hybrid optimization.

**Expected benefit:** Large reduction in agent turn latency and timeout risk without changing the model artifact.

**Risk:** Backend-specific tool/structured-output compatibility must be verified per version.

**Required regression tests:** Backend readiness + tool-calling + long-context probes.

**Verification criteria:** Selected backend passes functional probes and task-level run within timeout.

**Measured before:** ENR native median 0.7 tok/s (warm median 14.031s)

**Measured after:** Ollama 14.61 tok/s / llama.cpp 4.83 tok/s

## OPT-08 — HIGH — PROPOSED

**Problem:** EVO-Code sessions can end FAILED after Qwen3.8 repeatedly invokes delegate_task (e.g. task 'final'), even when independent hidden acceptance and tests pass.

**Evidence:** state=FAILED, acceptance=True, hidden=True, maven=True; loop evidence='Repeated equivalent tool call detected (delegate_task called 3 times without progress). Change the arguments or approach, or provide a final answer; repeating the same call will terminate the task.'

**Affected component:** `plugins/eu.kalafatic.evocode.harness/.../ToolCallingAgentLoop.java + DelegateTaskTool/schema/prompt`

**Root cause:** Qwen3.8 native tool calling sometimes emits repeated delegate_task calls at finalization; the loop guard aborts the session and verification/state coupling marks FAILED although workspace verification passed.

**Proposed solution:** Make terminal no-progress delegation recoverable: clarify final-answer vs delegation instructions/tool schema, treat repeated delegate_task with task 'final' or zero-progress as an explicit incomplete/finalization path, and preserve verified workspace evidence in session outcome (do not claim cognitive completion without evidence).

**Expected benefit:** Eliminates false FAILED sessions for correct implementations and improves autonomous API completion and trust in session state.

**Risk:** Medium — must not mask genuine tool-loop failures or misreport incomplete work as completed.

**Required regression tests:** Add ToolCallingAgentLoop/ToolLoopDetection tests for repeated delegate_task and final-answer transitions; rerun java-bugfix repetitions.

**Verification criteria:** Repeated runs end in a truthful terminal state consistent with deterministic verification and acceptance; no loop abort after correct fix.

## OPT-06 — MEDIUM — PROPOSED

**Problem:** Accepted EVO-Code sessions that modify source stop at WAITING_FOR_APPROVAL, reducing autonomous API completion.

**Evidence:** 5 runs ended awaiting human approval; hidden acceptance still evaluated independently.

**Affected component:** `Session approval policy / EvoCodeApi session flow`

**Root cause:** Product safety policy requires human approval for change sets.

**Proposed solution:** Provide an explicit configurable approval mode for benchmark/CI environments (not silent default) so autonomous runs can complete with auditable approval.

**Expected benefit:** Higher autonomous completion rate in controlled CI while retaining default safety.

**Risk:** Medium security/process risk if enabled by default; must remain opt-in.

**Required regression tests:** Approval-policy tests, security review.

**Verification criteria:** Opt-in mode documented and tested; default behavior unchanged.

## OPT-07 — MEDIUM — PLANNED_BENCHMARK_COVERAGE

**Problem:** Several requested autonomous workflow scenarios are defined but not yet executed in this pass (architecture refactoring, failing-build recovery, background-process sandbox workflow, incorrect-assumption adaptation, multi-agent ARCHITECT→BUILD→TESTER→REVIEWER→ARCHITECT).

**Evidence:** See AUTONOMOUS workflow status in raw results; only bugfix, feature, multi-module and test-generation workflows were executed for both agents.

**Affected component:** `Benchmark scenarios/fixtures/evaluators`

**Root cause:** Time/model-cost constraints and absence of dedicated fixtures/evaluators for those workflows.

**Proposed solution:** Add deterministic fixtures and hidden evaluators for refactoring, failing-build recovery, background process, assumption adaptation and multi-agent delegation; run with repetitions.

**Expected benefit:** Complete autonomous engineering coverage and stronger evidence for multi-agent behavior.

**Risk:** Low (benchmark-only).

**Required regression tests:** Fixture self-tests and baseline acceptance sanity checks.

**Verification criteria:** Each workflow has executable fixtures, independent hidden acceptance and preserved raw evidence.

## Status summary

Implemented/measured items: OPT-01, OPT-01A, OPT-02, OPT-03.
Proposed/planned items require separate authorized implementation in an isolated workspace; none were silently applied to production.
