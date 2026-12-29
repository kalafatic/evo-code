# Executive Summary — EVO-Code Engineering Benchmark (Qwen3.8 27B Dense)

Generated: 2026-12-27T20:46:43.294102+00:00

## Model identity and comparison types

| Property | Value |
|---|---|
| Display name | Qwen3.8 27B Dense (Qwen3.8-27B Q4_K_M) |
| Base model | qwen3.8:latest |
| Benchmark alias | qwen3.8-bench-32k:latest |
| Artifact path | /usr/share/ollama/.ollama/models/blobs/sha256-f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d |
| SHA-256 | f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d |
| SHA-256 verified | True |
| Size bytes | 16810714464 |
| Architecture | qwen35 |
| Parameters | 27320697856 (27.3B) |
| Quantization | Q4_K_M |
| Context (configured alias) | 32768 |
| Context (native GGUF) | 262144 |
| Temperature / top_p / top_k | 0.2 / 0.95 / 20 |
| Reasoning | default (medium, model default; not disabled) |
| Alias definition | FROM qwen3.8:latest; PARAMETER num_ctx 32768; PARAMETER temperature 0.2; all other defaults inherited (same model layer sha256-f5f1dd89...) |

**Comparison types kept separate:**

- **Same-model / same-backend primary:** EVO-Code vs OpenCode, exact Qwen3.8 GGUF blob via Ollama `qwen3.8-bench-32k:latest` (num_ctx 32768, temperature 0.2; OpenCode clean stock config).
- **Same-model / different-backend:** Ollama vs ENR native vs llama.cpp on the exact same blob (direct functional and performance probes).
- **Reference systems:** Aider CLI present but not benchmarked with Qwen3.8; Claude Code and Codex CLI unavailable. No fabricated scores.

## Scores (measured only; raw values alongside)

| Domain | Weight | EVO-Code | OpenCode | Basis |
|---|---|---|---|---|
| programming_correctness | 0.2 | 1 | 1 | hidden acceptance rate on Java bugfix/feature/multimodule tasks |
| architecture | 0.15 | 0.8 | N/A | source inspection for EVO-Code; OpenCode not inspected |
| tools | 0.15 | 1 | 1 | EVO-Code live tool matrix; OpenCode observed tool events only |
| sandbox_execution | 0.15 | 1 | N/A | EVO-Code live isolation/security/execution checks; OpenCode not tested |
| testing | 0.15 | 1 | 1 | testgen + mutation detection + tests-added scoring |
| autonomous_engineering | 0.1 | 0.7 | 0.95 | acceptance completion (0.7) + API completion (0.3); EVO-Code approval state counted |
| performance_efficiency | 0.1 | 1 | 0.532 | accepted tasks per wall-clock hour (EVO 13.947, OpenCode 7.4229) normalized to best |

- **EVO-Code weighted score:** 0.94 (weight coverage 1.0; missing: none)
- **OpenCode weighted score (measured domains only):** 0.926 (weight coverage 0.7; missing: architecture, sandbox_execution)
- Scores are not directly equivalent where coverage differs; missing domains are never counted as passing.

## Key measured results

- **Tools:** 15/15 checks passed (success 1); median latency 0.0598 s; multi-tool workflow PASS.
- **Sandbox:** 15/15 checks passed; functional workspace boundary PASS.
- **Architecture:** source inspection score 0.8; 3 findings; 12 bundles, 62162 Java LOC.
- **Programming:** java-bugfix: EVO-Code 1 (3/3), OpenCode 1 (3/3); java-feature: EVO-Code 1 (1/1), OpenCode 1 (1/1); java-multimodule: EVO-Code 1 (1/1), OpenCode 1 (1/1); java-testgen: EVO-Code 1 (1/1), OpenCode 1 (1/1)
- **Testing:** EVO-Code testing score 1; OpenCode 1.
- **Backends:** Ollama: loaded=PASS, warm median 4.066s, 14.61 tok/s, tool-call=PASS, long-context=PASS; ENR native: loaded=PASS, warm median 14.031s, 0.7 tok/s, tool-call=FAIL, long-context=PASS; llama.cpp: loaded=PASS, warm median 11.143s, 4.83 tok/s, tool-call=PASS, long-context=PASS

## Main strengths

- Live tool matrix passes 15/15 checks with median latency 0.0598 s; multi-tool workflow passes.
- Modular OSGi architecture with explicit services and source-inspection score 0.8.
- Java programming hidden-acceptance score 1 across bugfix/feature/multi-module tasks.
- Qwen3.8 native tool-call generation and continuation succeed through Ollama (and were verified on the same artifact).
- Explicit 32K alias evaluates the full long-context probe (5228 prompt tokens, marker recovered).

## Main weaknesses

- Qwen3.8 generation throughput median: Ollama 14.61 tok/s, llama.cpp 4.83 tok/s, ENR native 0.7 tok/s.
- EVO-Code sessions that modify files stop at WAITING_FOR_APPROVAL without human approval, reducing autonomous API completion.
- Default qwen3.8:latest context truncation and token-estimate risk require explicit context configuration/calibration.
- ENR native local Qwen3.8 models are text-only at the tool interface (tool-calling probe rejected: 'does not support tools'), so ENR cannot serve tool-based EVO-Code agent loops for this model.
- Strict structured JSON probe failed on ENR native and llama.cpp (JSON wrapped in Markdown fences); Ollama passed.
- Some EVO-Code sessions ended FAILED despite independent acceptance passing, because Qwen3.8 repeatedly called a tool (delegate_task/shell) or emitted malformed tool format.
- Baseline EvaluationEngine sends a system-only request that Qwen3.8 rejects (HTTP 500 no user query), making independent LLM evaluation inconclusive; isolated OPT-01A fixes this.
- ContextEngine's 4-chars/token heuristic underestimates Qwen3.8 prompt tokens by up to ~48-61% in measured runs, shrinking the context safety margin.
- OpenCode timed out at the harness timeout on java-testgen (rc=124) although its workspace passed independent acceptance; OpenCode token usage was ~87-103K tokens per task.

## Critical / high findings

- **D-001 [high/PROVIDER_FAILURE] EvaluationEngine system-only request rejected by Qwen3.8 chat renderer** — 5 EVO-Code run(s) report: qwen38-evo-code-java-bugfix-r1: [DETERMINISTIC VERIFICATION] deterministic verification passed: 1 successful build/test execution(s). LLM evaluation unavailable: Independent evaluation could not run: Provider returned HTTP 500: {"error":"no user query found in messages"}; qwen38-evo-code-java-bugfix-r3: [DETERMINISTIC VERIFICATION] deterministic verification passed: 1 successful build/test execution(s). LLM evaluation unavailable: Independent evaluation could not run: Provider returned HTTP 500: {"error":"no user query found in messages"}; qwen38-evo-code-java-feature-r1: [DETERMINISTIC VERIFICATION] deterministic verification passed: 1 successful build/test execution(s). LLM evaluation unavailable: Independent evaluation could not run: Provider returned HTTP 500: {"error":"no user query found in messages"}; qwen38-evo-code-java-multimodule-r1: [DETERMINISTIC VERIFICATION] deterministic verification passed: 1 successful build/test execution(s). LLM evaluation unavailable: Independent evaluation could not run: Provider returned HTTP 500: {"error":"no user query found in messages"} Improvement: Add a bounded user-role evaluation request after the system evidence/instructions (implemented in isolated OPT-01A patch).
- **D-002 [high/INFERENCE_BACKEND_FAILURE] ENR native Qwen3.8 generation throughput is far below Ollama/llama.cpp** — ENR native median 0.7 tok/s vs Ollama 14.61 tok/s and llama.cpp 4.83 tok/s on the same GGUF blob. Improvement: Prefer Ollama/llama.cpp for Qwen3.8 agent execution or optimize ENR hybrid execution; document runtime recommendation.
- **D-003 [high/TOOL_CALL_FORMAT_FAILURE] ENR native tool-call generation/continuation failed** — error={"error":"Model 'sha256-f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d' does not support tools (local ENR models are text-only)"} Improvement: Use a tool-capable backend/protocol for Qwen3.8 or implement tool-calling in the backend.
- **D-006 [high/CONTEXT_FAILURE] qwen3.8:latest without explicit num_ctx truncates long prompts** — Approx 6000-token prompt evaluated 2050 prompt tokens and missed marker in default tag; prompt_tokens=2050 success=False. Improvement: Use explicit 32K alias or add provider num_ctx configuration support and propagate effective context to ContextBudget.
- **D-009 [high/RECOVERY_FAILURE] EVO-Code session ended FAILED although independent acceptance passed (qwen38-evo-code-java-bugfix-r2)** — state=FAILED, acceptance=True, hidden=True, maven=True; loop evidence='Repeated equivalent tool call detected (delegate_task called 3 times without progress). Change the arguments or approach, or provide a final answer; repeating the same call will terminate the task.' Improvement: Clarify final-answer vs delegation protocol, treat terminal no-progress delegation as a recoverable final/INCOMPLETE outcome instead of FAILED when independent verification passed, or improve Qwen3.8 tool-choice prompting; add regression test for repeated delegate_task.

## Optimization progress

- **OPT-01 — HIGH — IMPLEMENTED_ISOLATED_MEASURED:** OllamaProvider ignores explicit context configuration and budgets against native context metadata even when the Ollama server uses a smaller default context.
- **OPT-01A — HIGH — IMPLEMENTED_ISOLATED_MEASURED:** EvaluationEngine sends only a system message; Qwen3.8 Ollama chat renderer rejects the request with HTTP 500 'no user query found in messages', making independent evaluation inconclusive.
- **OPT-02 — HIGH — MEASURED_CONFIGURATION:** Qwen3.8 reasoning mode changes correctness/latency trade-off for EVO-Code coding tasks.
- **OPT-03 — HIGH — MEASURED_CONFIGURATION:** Inference backend performance for Qwen3.8 differs dramatically; default ENR native routing is not optimal for this 27B dense model.
- **OPT-08 — HIGH — PROPOSED:** EVO-Code sessions can end FAILED after Qwen3.8 repeatedly invokes delegate_task (e.g. task 'final'), even when independent hidden acceptance and tests pass.
- **OPT-06 — MEDIUM — PROPOSED:** Accepted EVO-Code sessions that modify source stop at WAITING_FOR_APPROVAL, reducing autonomous API completion.
- **OPT-07 — MEDIUM — PLANNED_BENCHMARK_COVERAGE:** Several requested autonomous workflow scenarios are defined but not yet executed in this pass (architecture refactoring, failing-build recovery, background-process sandbox workflow, incorrect-assumption adaptation, multi-agent ARCHITECT→BUILD→TESTER→REVIEWER→ARCHITECT).

Implemented/measured items: 4/7.

## Final answers

1. **What is EVO-Code doing well with Qwen3.8?** Live tool matrix passes 15/15 checks with median latency 0.0598 s; multi-tool workflow passes. Modular OSGi architecture with explicit services and source-inspection score 0.8. Java programming hidden-acceptance score 1 across bugfix/feature/multi-module tasks. Qwen3.8 native tool-call generation and continuation succeed through Ollama (and were verified on the same artifact).
2. **Where is it weaker than leading alternatives?** Qwen3.8 generation throughput median: Ollama 14.61 tok/s, llama.cpp 4.83 tok/s, ENR native 0.7 tok/s. EVO-Code sessions that modify files stop at WAITING_FOR_APPROVAL without human approval, reducing autonomous API completion. Default qwen3.8:latest context truncation and token-estimate risk require explicit context configuration/calibration. ENR native local Qwen3.8 models are text-only at the tool interface (tool-calling probe rejected: 'does not support tools'), so ENR cannot serve tool-based EVO-Code agent loops for this model. Strict structured JSON probe failed on ENR native and llama.cpp (JSON wrapped in Markdown fences); Ollama passed.
3. **Why is it weaker?** Measured root causes are: Ollama context/default-tag mismatch and missing explicit num_ctx support (OPT-01); EvaluationEngine system-only request rejected by Qwen3.8 (OPT-01A); Qwen3.8 tool-loop/tool-format instability causing false FAILED states (OPT-08); context token-estimate underestimation (ARCH-Q3); and ENR native throughput/tool-support limitations (OPT-03). Live sandbox checks all passed in this run; sandbox is not a measured weakness here.
4. **Which model/backend/provider/implementation/configuration is responsible?** Direct probes isolate backend performance (Ollama vs ENR native vs llama.cpp) from harness effects; task failures are classified in diagnostic records. No failure is attributed to Qwen3.8 without evidence.
5. **What should be improved first?** OPT-01 — OllamaProvider ignores explicit context configuration and budgets against native context metadata even when the Ollama server uses a smaller default context.
6. **Optimal EVO-Code configuration for Qwen3.8 (measured):** explicit 32K context alias (`qwen3.8-bench-32k:latest`, same blob) or explicit provider num_ctx support; default medium reasoning unless experiment proves reduced mode acceptable; backend selection per OPT-03.
7. **Best inference backend overall (measured):** Ollama (14.61 tok/s, tool-call PASS, long-context PASS, strict JSON PASS) is the best overall backend for tool-using EVO-Code agent work on this hardware; llama.cpp (4.83 tok/s) passes tool-call/long-context but returned fenced JSON in the strict structured probe. ENR native is functionally limited (tool interface unsupported, 0.7 tok/s) and not recommended for agent loops.
8. **How much improvement was actually measured?** reported_context=262144, request_num_ctx=not sent, long_task_success=False, prompt_tokens=None -> reported_context=16384, request_num_ctx=16384, long_task_success=True, prompt_tokens=9480

## Status

`COMPLETED_WITH_LIMITATIONS` — all executed checks are preserved as raw evidence; unexecuted workflow scenarios and unavailable competitors are explicitly marked NOT_TESTED/PARTIAL.
