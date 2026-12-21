# EVO-Code Engineering Benchmark — Executive Summary

Generated: 2026-12-21T12:32:41.532684+00:00
Selected LLM: **MIMO (MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0)** (`mimo-bench-16k:latest`, Ollama backend `http://127.0.0.1:11434`, context 16384)

## Scores

| System | Weighted score | Domain coverage | Note |
| --- | --- | --- | --- |
| EVO-Code | 0.519 | 100% | Baseline product; compared configuration uses Ollama MIMO runtime (default ENR runtime failed) |
| OpenCode | 0.904 | 70% | Same MIMO model/backend via temporary OpenCode config; measured domains only |
| Aider | N/A | 0% | CLI 0.86.2 present, not benchmarked |
| Claude Code | N/A | 0% | CLI not installed |
| Codex | N/A | 0% | CLI not installed |

## Domain scores

| Domain | Weight | EVO-Code | OpenCode | Basis |
| --- | --- | --- | --- | --- |
| programming_correctness | 20% | 0.333 | 1 | mean hidden-acceptance pass rate over java-bugfix(3), java-feature(1), java-multimodule(1) |
| architecture | 15% | 0.4 | N/A | EVO-Code source-inspection severity penalty; OpenCode source not audited (N/A) |
| tools | 15% | 1 | 0.991 | EVO-Code 15-check tool matrix success; OpenCode observed tool-event completion rate (partial coverage) |
| sandbox_execution | 15% | 0.68 | N/A | EVO-Code sandbox checks weighted functional/security/execution; OpenCode not independently tested (N/A) |
| testing | 15% | 0 | 1 | 0.4 (Maven pass on unchanged impl AND production unchanged AND tests-added>0) + 0.4 mutation detection + 0.2 tests added |
| autonomous_engineering | 10% | 0.4 | 1 | 0.7 acceptance completion + 0.3 API COMPLETED/returncode-0 completion; EVO-Code change sets await explicit human approval |
| performance_efficiency | 10% | 1 | 0.344 | paired mean duration ratio on tasks where both agents produced accepted runs (java-bugfix); faster=1.0. EVO-Code had no accepted runs for feature/multimodule/testgen, so those timings are not used for a speed score. EVO-Code token accounting unavailable. |

## Main strengths

- Native OSGi bundle architecture with clear separation of core, config, repositories, harness, persistence, server and UI.
- Single ToolEngine with audit/events and a large live tool catalog including Java/JDT/PDE analysis.
- Single ExecutionService with bounded output, process-tree cancellation and workspace path containment helper.
- Works with MIMO on the Ollama runtime; hidden acceptance passes are achieved in automated runs once configured.
- Explicit human approval gate for change sets plus deterministic verification store and independent evaluator hooks.

## Main weaknesses

- Default ENR runtime cannot run MIMO hybrid model; requires configuration switch to Ollama.
- Shell environment sanitization misses DEEPSEEK_API_KEY and arbitrary secret patterns (live canary leak).
- DeterministicVerifier treats any historical failure as current failure; focused baseline test returns FAIL for failed-then-passed retry (fixed in isolated copy).
- No OS-level sandbox/namespaces/cgroups/network isolation; shell can read outside workspace and open network sockets.
- Context management is character-capped without token budgeting/compression; model default 4096 context too small for agent prompts.
- Code-change sessions stop at WAITING_FOR_APPROVAL and require human approval before API COMPLETED, reducing fully autonomous completion.
- EVO-Code session API lacks token-usage accounting; provider transport is shared via HttpLlmSupport (no duplication defect found).
- Strict JSON tool-call parser aborts sessions when MIMO emits XML or hybrid JSON/XML tool calls (measured protocol failures).
- Concurrent mutating tool calls on one session conflict (measured 1/5 concurrent shell success; HTTP 409 session-transition race).
- MCP integration missing from EVO-Code live tool catalog.

## Critical and high findings

- **ARCH-01** (critical): Shell environment sanitization is a fixed deny-list missing DEEPSEEK_API_KEY
- **ARCH-02** (high): DeterministicVerifier fails a session if any historical build/test run failed
- **ARCH-03** (high): Default ENR runtime cannot execute MIMO hybrid model
- **ARCH-05** (high): Tool-call protocol parser accepts strict JSON only; malformed local-model tool outputs abort sessions
- **DIAG-ENR-01**: ENR default runtime cannot serve MIMO (success=False).
- **DIAG-CTX-01**: MIMO Ollama default 4096 context rejected >4K prompts; 16384 alias succeeded=True.

## Optimization progress

| ID | Priority | Status | Problem | Before → After (if measured) |
| --- | --- | --- | --- | --- |
| OPT-01 | P0 | IMPLEMENTED_AND_MEASURED_ISOLATED | Shell env sanitization leaks DEEPSEEK_API_KEY and unknown *_SECRET env vars. | environment checks 1/3; DEEPSEEK_API_KEY leaked → environment checks 3/3; canary leak absent |
| OPT-02 | P0 | IMPLEMENTED_AND_VERIFIED_ISOLATED | DeterministicVerifier marks session FAILED if any historical build/test attempt failed, even after a later successful retry. | focused baseline tests: {'tests_run': 6, 'failures': 1, 'errors': 0, 'skipped': 0} with failed-then-passed retry returning FAIL; baseline java-bugfix API states: FAILED, WAITING_FOR_APPROVAL (COMPLETED 0/3) → focused optimized tests: {'tests_run': 6, 'failures': 0, 'errors': 0, 'skipped': 0}; optimized java-bugfix acceptance=True state=WAITING_FOR_APPROVAL (EVO-Code requires human approval for change sets) |
| OPT-03 | P0 | MEASURED_CONFIGURATION | Default EVO-Code runtime enr-ollama cannot execute MIMO; tasks cannot start. | ENR default fails/timeouts on MIMO → Ollama warm mean 0.745s; EVO-Code tasks run |
| OPT-04 | P1 | MEASURED_CONFIGURATION | MIMO Ollama default num_ctx=4096 cannot fit coding-agent system prompt (OpenCode ~7794 tokens; EVO-Code tool prompt also large). | 4096 fails → 16384 succeeds |
| OPT-05 | P1 | PROPOSED_NOT_IMPLEMENTED | No OS-level sandbox/container boundary; shell can read outside workspace and open network sockets; no CPU/memory limits. | NOT_IMPLEMENTED / no measured delta |
| OPT-06 | P1 | PROPOSED_NOT_IMPLEMENTED | Context management uses fixed character caps (40 messages, 2000 chars/message, 256KiB tool output) without token budgeting or compression. | NOT_IMPLEMENTED / no measured delta |
| OPT-07 | P1 | PROPOSED_NOT_IMPLEMENTED | Concurrent mutating tool executions on one session conflict because session RUNNING/SUSPENDED transitions are not atomic. | NOT_IMPLEMENTED / no measured delta |
| OPT-08 | P2 | PROPOSED_NOT_IMPLEMENTED | EVO-Code session API does not expose model token usage, preventing fair token-efficiency comparison. | NOT_IMPLEMENTED / no measured delta |
| OPT-09 | P1 | PROPOSED_NOT_IMPLEMENTED | Every EVO-Code change set stops at WAITING_FOR_APPROVAL, so no coding task completes autonomously without a human reviewer. | NOT_IMPLEMENTED / no measured delta |
| OPT-10 | P1 | PROPOSED_NOT_IMPLEMENTED | EVO-Code fails or ignores valid coding actions when a local model emits XML or hybrid JSON/XML tool-call responses. | NOT_IMPLEMENTED / no measured delta |

## What EVO-Code is doing well / weaker

EVO-Code has a strong modular OSGi architecture, rich Java tooling, single-authority ToolEngine/ExecutionService primitives and works with MIMO when configured to Ollama. It is weaker on runtime readiness (ENR MIMO failure), security isolation (secret env leak/no OS sandbox), retry completion correctness (DeterministicVerifier), human-approval gating of every change set, token/context management and token-usage telemetry. Exact measured evidence is in `raw-results.json` and per-domain reports.

## Methodology, limitations and evidence status

- One model (MIMO 9B Q8_0) on one local Ollama backend; path/cold-warm/repetition details are recorded in `raw-results.json` and `benchmark-configurations.json`.
- java-bugfix executed 3 repetitions per agent; java-feature, java-multimodule and java-testgen executed 1 repetition per agent. Small sample sizes limit statistical claims.
- OpenCode architecture and sandbox domains were not independently audited/tested; these are `N/A` for OpenCode, and its overall score is renormalized over measured domains with coverage disclosed.
- Aider was not benchmarked; Claude Code and Codex CLIs are unavailable. No best-available comparison is claimed; only the same-model comparison is complete for the measured domains.
- ENR runtime failure is recorded as an infrastructure/provider failure; Ollama was used for both agents to keep the model and backend identical.
- Visible failures, timeouts and pending human approvals are preserved in raw run evidence and diagnostics; they are never converted to PASS.
