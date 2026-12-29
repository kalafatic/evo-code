# Optimization Roadmap

Baseline → diagnostics → root cause → isolated implementation → regression → repeat benchmark.

## OPT-01 — P0 — IMPLEMENTED_AND_MEASURED_ISOLATED

**Problem:** Shell env sanitization leaks DEEPSEEK_API_KEY and unknown *_SECRET env vars.

**Evidence:** Live sandbox baseline: canary DEEPSEEK_API_KEY leaked; optimized isolated server blocks all three env canaries. Source uses static 12-key deny-list.

**Affected component:** `ExecutionService`

**Root cause:** Static 12-key deny-list without wildcard/secret pattern coverage.

**Proposal:** Add DEEPSEEK_API_KEY and strip keys matching *_API_KEY, *_SECRET, *_PASSWORD, *_TOKEN, *_CREDENTIALS.

**Expected benefit:** Eliminates credential leakage through shell tool; raises security posture.

**Risk:** Low: only environment variables matching secret patterns are removed.

**Regression tests / verification:** Sandbox environment checks (OPENAI/DEEPSEEK/UNKNOWN canaries); existing ExecutionService tests.

**Verification criteria:** Baseline env checks passed 1/3 -> optimized 3/3; no test regressions.

**Measured before:** environment checks 1/3; DEEPSEEK_API_KEY leaked

**Measured after:** environment checks 3/3; canary leak absent

**Isolated patch:** `evidence/optimization/isolated-fixes.patch`

## OPT-02 — P0 — IMPLEMENTED_AND_VERIFIED_ISOLATED

**Problem:** DeterministicVerifier marks session FAILED if any historical build/test attempt failed, even after a later successful retry.

**Evidence:** Source inspection: `if (!failures.isEmpty())` evaluates all historical BuildResults, so an initial failing test run followed by a passing retry is permanently recorded as a failure whenever the LLM evaluator is inconclusive. Focused regression test proves baseline returns FAIL for failed-then-passed; optimized returns PASS.

**Affected component:** `DeterministicVerifier`

**Root cause:** Missing latest-per-(kind,command) supersession semantics.

**Proposal:** Evaluate only latest BuildResult per kind+command; later failure still fails, later success supersedes earlier failure.

**Expected benefit:** Correct deterministic completion after recovery; removes false negatives in workflow metrics.

**Risk:** Low-medium: must ensure later failure still overrides earlier success (covered by new test).

**Regression tests / verification:** DeterministicVerifierTest (existing + new successfulRetrySupersedesEarlierFailure and laterFailureSupersedesEarlierSuccess).

**Verification criteria:** Baseline focused test run: {'tests_run': 6, 'failures': 1, 'errors': 0, 'skipped': 0} (expected failure observed=True); optimized focused test run: {'tests_run': 6, 'failures': 0, 'errors': 0, 'skipped': 0}. Live isolated java-bugfix acceptance=True, state=WAITING_FOR_APPROVAL.

**Measured before:** focused baseline tests: {'tests_run': 6, 'failures': 1, 'errors': 0, 'skipped': 0} with failed-then-passed retry returning FAIL; baseline java-bugfix API states: FAILED, WAITING_FOR_APPROVAL (COMPLETED 0/3)

**Measured after:** focused optimized tests: {'tests_run': 6, 'failures': 0, 'errors': 0, 'skipped': 0}; optimized java-bugfix acceptance=True state=WAITING_FOR_APPROVAL (EVO-Code requires human approval for change sets)

**Isolated patch:** `evidence/optimization/isolated-fixes.patch`

## OPT-03 — P0 — MEASURED_CONFIGURATION

**Problem:** Default EVO-Code runtime enr-ollama cannot execute MIMO; tasks cannot start.

**Evidence:** ENR probe success=False elapsed=12.013s; Ollama warm mean=0.745s; missing GatedDeltaNet class in ENR log.

**Affected component:** `Runtime default configuration / ENR provider integration`

**Root cause:** ENR hybrid-architecture support missing for qwen35 MIMO; EVO-Code default config points at ENR.

**Proposal:** Select working Ollama runtime with MIMO alias by default in benchmark/EVO-Code config; separately repair ENR model support.

**Expected benefit:** Immediate task execution capability (0% -> working) with measured latency.

**Risk:** Configuration change must not silently switch runtime; require explicit verified selection.

**Regression tests / verification:** Runtime probe (ENR fails, Ollama succeeds), EVO-Code task run.

**Verification criteria:** Health+runtime reachable and task completes with EVO-Code config B.

**Measured before:** ENR default fails/timeouts on MIMO

**Measured after:** Ollama warm mean 0.745s; EVO-Code tasks run

## OPT-04 — P1 — MEASURED_CONFIGURATION

**Problem:** MIMO Ollama default num_ctx=4096 cannot fit coding-agent system prompt (OpenCode ~7794 tokens; EVO-Code tool prompt also large).

**Evidence:** Context experiment: default_4096 success=False, alias_16384 success=True; OpenCode context probe: default_4096=False, alias_16384=True

**Affected component:** `Model/provider configuration and context budget`

**Root cause:** Ollama model alias default context; agent framework does not set/verify num_ctx against model context.

**Proposal:** Use benchmark alias (same GGUF blob, num_ctx=16384) or expose provider context configuration; add context budget validation.

**Expected benefit:** Prevents context-overflow failures and compaction errors; enables both agents to run same-model tasks.

**Risk:** Higher KV-cache memory with larger context.

**Regression tests / verification:** Context probe at 4096 vs 16384; OpenCode/EVO-Code tiny prompt run.

**Verification criteria:** Default 4096 rejects long prompt, 16384 succeeds for both agents.

**Measured before:** 4096 fails

**Measured after:** 16384 succeeds

## OPT-05 — P1 — PROPOSED_NOT_IMPLEMENTED

**Problem:** No OS-level sandbox/container boundary; shell can read outside workspace and open network sockets; no CPU/memory limits.

**Evidence:** Sandbox baseline checks 11/15 passed; filesystem_boundary/network_boundary checks failed; source ShellTool spawns /bin/bash directly.

**Affected component:** `ShellTool / ExecutionService`

**Root cause:** Process execution confines cwd only; no namespaces, seccomp, cgroups or network isolation.

**Proposal:** Add optional OS sandbox (bubblewrap/unprivileged user namespace, cgroup v2 limits, network deny) and document trust boundary.

**Expected benefit:** Converts functional containment into actual security boundary.

**Risk:** Compatibility issues for builds/tools needing network; must be configurable and tested.

**Regression tests / verification:** Path traversal, symlink, outside-read, socket-connect, timeout/kill, concurrent execution, build with/without network.

**Verification criteria:** All security checks pass with sandbox enabled; normal build/test still works.

## OPT-06 — P1 — PROPOSED_NOT_IMPLEMENTED

**Problem:** Context management uses fixed character caps (40 messages, 2000 chars/message, 256KiB tool output) without token budgeting or compression.

**Evidence:** ContextEngine MAX_HISTORY_MESSAGES=40; token_budgeting=False

**Affected component:** `ContextEngine / ToolCallingAgentLoop`

**Root cause:** No model-aware tokenizer/token accounting; truncation is byte/char based.

**Proposal:** Add model context-window metadata and token-aware budget, bounded tool output summarization and history compression.

**Expected benefit:** Lower overflow risk, fewer wasted tokens, better recovery from long tool output.

**Risk:** Tokenizer dependency/approximation; preserve raw evidence artifacts separately.

**Regression tests / verification:** Token budget tests for 4K/16K contexts; tool output truncation tests; long-history task scenario.

**Verification criteria:** No context overflow errors across 3 task classes; token usage reported in API.

## OPT-07 — P1 — PROPOSED_NOT_IMPLEMENTED

**Problem:** Concurrent mutating tool executions on one session conflict because session RUNNING/SUSPENDED transitions are not atomic.

**Evidence:** Sandbox concurrency measurement: 1/5 concurrent shell calls succeeded in 0.0495s; the other 4 returned HTTP 409 'Invalid session transition SUSPENDED -> SUSPENDED / RUNNING -> RUNNING'. EvoCodeApi.executeTool transitions session state per HTTP request before/after tool execution.

**Affected component:** `EvoCodeApi.executeTool / SessionService transition concurrency`

**Root cause:** Read-modify-write of session state around tool execution is not serialized (no per-session lock or atomic transition).

**Proposal:** Serialize mutating tool execution per session (or use an atomic compare/refcount state guard), while allowing read-only tools concurrently; return a clear 409 only for genuine conflicts.

**Expected benefit:** Reliable concurrent tool/workflow execution and fewer spurious failures under parallel callers.

**Risk:** Per-session serialization may reduce throughput; scope lock to mutating tools and test concurrency limits.

**Regression tests / verification:** Concurrent shell calls on same session (expect 5/5), concurrent read-only tools, state transition tests.

**Verification criteria:** Concurrent shell success increases from 1/5 to 5/5 with no state corruption or lost tool calls.

## OPT-08 — P2 — PROPOSED_NOT_IMPLEMENTED

**Problem:** EVO-Code session API does not expose model token usage, preventing fair token-efficiency comparison.

**Evidence:** performance.tokens_by_task shows null for EVO-Code runs; OpenCode step_finish exposes input/output/cache/reasoning tokens.

**Affected component:** `Provider/session API telemetry`

**Root cause:** Token usage from provider responses is not persisted/surfaced in /api/v1/sessions/{id}.

**Proposal:** Capture usage metadata from providers (prompt/completion/cached) and include in session/tool-call API.

**Expected benefit:** Enables accuracy/efficiency optimization and cost accounting.

**Risk:** Low; additive API fields.

**Regression tests / verification:** Provider usage parsing tests; API schema tests; run benchmark token comparison.

**Verification criteria:** EVO-Code raw-results token consumption populated for all tasks.

## OPT-09 — P1 — PROPOSED_NOT_IMPLEMENTED

**Problem:** Every EVO-Code change set stops at WAITING_FOR_APPROVAL, so no coding task completes autonomously without a human reviewer.

**Evidence:** EVO-Code task API COMPLETED count across benchmark tasks: 1/6; sessions awaiting human approval=1. SessionExecutor.completeAndTransition uses WAITING_FOR_APPROVAL whenever changes are non-empty.

**Affected component:** `SessionExecutor / ReviewService / approval policy`

**Root cause:** Approval policy is unconditional for change sets; no opt-in autonomous auto-approval even after deterministic verification PASS.

**Proposal:** Keep human review as default, but add an explicit configurable autonomous policy that auto-approves only when verification verdict is VERIFIED and deterministic build/test evidence passes; always record review/audit entries.

**Expected benefit:** Improves autonomous completion for trusted/CI workflows without weakening verified-change safety.

**Risk:** Incorrect auto-approval could merge unverified changes; require explicit enablement and verification gate.

**Regression tests / verification:** Approval policy unit tests (default requires review; auto mode requires PASS verification; failed verification remains blocked).

**Verification criteria:** In auto mode, verified bugfix session reaches COMPLETED; default mode still ends WAITING_FOR_APPROVAL.

## OPT-10 — P1 — PROPOSED_NOT_IMPLEMENTED

**Problem:** EVO-Code fails or ignores valid coding actions when a local model emits XML or hybrid JSON/XML tool-call responses.

**Evidence:** 5/6 EVO-Code runs contained XML/non-JSON tool-call output: implementer-side failures=3 (evo-code-java-feature-r1, evo-code-java-multimodule-r1, evo-code-java-testgen-r1); explicit PROTOCOL ERROR aborts=2 (evo-code-java-feature-r1, evo-code-java-testgen-r1); evaluator-side INCONCLUSIVE fallbacks=2 (evo-code-java-bugfix-r2, evo-code-java-bugfix-r3). ToolCallingAgentLoop requires strict JSON {tool|final}. OpenCode completed the same model/backend feature, multimodule and testgen tasks.

**Affected component:** `ToolCallingAgentLoop.classifyAction / provider response parsing`

**Root cause:** Strict text protocol parsing with no recovery for common local-model tool encodings; repeated malformed responses consume iterations and abort the session.

**Proposal:** Add schema-validated tolerant extraction for XML/function tool tags and hybrid JSON fragments, a single constrained retry per malformed turn, and explicit diagnostics; never execute unvalidated arguments.

**Expected benefit:** Improves acceptance and autonomous completion on local 9B models without relaxing tool safety.

**Risk:** Incorrect extraction could select wrong tool/args; mitigate with JSON-schema validation, tool allow-list and audit logging; preserve raw model output.

**Regression tests / verification:** Parser unit tests for valid JSON, XML function tags, hybrid JSON/XML, truncated JSON, hostile/malformed content; ensure invalid inputs still rejected.

**Verification criteria:** Protocol-error aborts decrease in repeated benchmark runs; hidden acceptance remains judged independently; no unsafe tool executes on malformed input.

## Measured progress summary

Implemented/measured items: OPT-01, OPT-02, OPT-03, OPT-04.

Production repository was not modified; isolated patch is retained as evidence.
