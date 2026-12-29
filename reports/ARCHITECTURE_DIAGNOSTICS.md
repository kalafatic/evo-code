# Architecture Diagnostics — EVO-Code with Qwen3.8

Generated: 2026-12-27T20:46:43.294102+00:00  
Source snapshot: `/tmp/opencode/qwen38-bench/workspace-base` (isolated baseline copy; production repository not modified).

## Source inspection metrics

| Metric | Value |
|---|---|
| Java files | 367 |
| Java LOC | 62162 |
| Bundles | 12 |
| Packages | 65 |
| Interfaces / records / enums | 76 / 164 / 37 |
| Test files | 120 |
| TODO/FIXME markers | 2 |
| synchronized occurrences | 99 |
| Duplicate class-name candidates | 14 |
| Provider adapters | OllamaProvider.java, OpenAiCompatibleProvider.java, EnrProvider.java |
| Shared HTTP support | {'shared_http_support_present': True, 'shared_http_support_lines': 447, 'shared_http_support_has_retry': True} |
| Architecture score | 0.8 |

## Agent runtime / provider integration observations

- Agent loop max iterations: 40; history max messages: 40; context token budgeting reported: True.
- Protocol parser strict-with-abort: True; server session transition without lock flag: False.
- Architecture fix flags: `{"env_sanitization": true, "deterministic_verifier_retry": true, "token_aware_context_budget": true, "tolerant_tool_call_protocol": true, "os_level_sandbox": true, "session_concurrency_lock": true}`.
- Default sanitized env keys: `OPENAI_API_KEY, ANTHROPIC_API_KEY, GITHUB_TOKEN, GH_TOKEN, AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY, AWS_SESSION_TOKEN, NPM_TOKEN, NUGET_API_KEY, GOOGLE_API_KEY, GOOGLE_APPLICATION_CREDENTIALS, DEEPSEEK_API_KEY`; DEEPSEEK key covered: True.
- EVO-Code task token accounting evidence: 6 runs reported provider prompt tokens.
- Qwen3.8 provider context issue (measured): `qwen3.8:latest` default tag truncates long prompts; explicit 32K alias avoids it. EVO-Code `OllamaProvider` does not send an explicit `num_ctx` option and reports native context metadata when the tag lacks num_ctx.

## Source-inspection findings

| ID | Severity | Category | Finding | Component | Smallest improvement |
|---|---|---|---|---|---|
| ARCH-Q1 | high | CONTEXT_FAILURE | OllamaProvider does not send/derive an explicit num_ctx context window | plugins/eu.kalafatic.evocode.config/.../OllamaProvider.java | Support explicit runtime num_ctx configuration and report it as effective context; send options.num_ctx in blocking and streaming requests. |
| ARCH-Q2 | medium | PROVIDER_FAILURE | EvaluationEngine sends only a system message, rejected by Qwen3.8 chat renderer | plugins/eu.kalafatic.evocode.harness/.../EvaluationEngine.java | Include a bounded user turn after the system evidence/instructions so the Qwen3.8 chat template has a user query. |
| ARCH-Q3 | medium | CONTEXT_FAILURE | ContextEngine 4-chars/token estimate underestimates Qwen3.8 prompt tokens | plugins/eu.kalafatic.evocode.harness/.../ContextEngine.java | Use a conservative/calibrated token estimate for Qwen3.8 or provider-reported prompt tokens to adjust subsequent budget. |

## Qwen3.8-specific diagnostics (measured)

### D-001 — high — EvaluationEngine system-only request rejected by Qwen3.8 chat renderer

- **What happened:** 5 EVO-Code run(s) report: qwen38-evo-code-java-bugfix-r1: [DETERMINISTIC VERIFICATION] deterministic verification passed: 1 successful build/test execution(s). LLM evaluation unavailable: Independent evaluation could not run: Provider returned HTTP 500: {"error":"no user query found in messages"}; qwen38-evo-code-java-bugfix-r3: [DETERMINISTIC VERIFICATION] deterministic verification passed: 1 successful build/test execution(s). LLM evaluation unavailable: Independent evaluation could not run: Provider returned HTTP 500: {"error":"no user query found in messages"}; qwen38-evo-code-java-feature-r1: [DETERMINISTIC VERIFICATION] deterministic verification passed: 1 successful build/test execution(s). LLM evaluation unavailable: Independent evaluation could not run: Provider returned HTTP 500: {"error":"no user query found in messages"}; qwen38-evo-code-java-multimodule-r1: [DETERMINISTIC VERIFICATION] deterministic verification passed: 1 successful build/test execution(s). LLM evaluation unavailable: Independent evaluation could not run: Provider returned HTTP 500: {"error":"no user query found in messages"}
- **Where:** plugins/eu.kalafatic.evocode.harness/.../EvaluationEngine.java
- **Cause:** EvaluationEngine.evaluateWith sends only a system ChatMessage; Qwen3.8 Ollama renderer requires a user query, returning HTTP 500 so independent evaluation is always INCONCLUSIVE on baseline.
- **Reproducible:** YES — preserved run evidence; reproduced by source inspection
- **Competing implementations:** Not applicable (EVO-Code internal evaluation path)
- **Smallest improvement:** Add a bounded user-role evaluation request after the system evidence/instructions (implemented in isolated OPT-01A patch).
- **Verification:** Optimized context run persisted EVALUATION_COMPLETED verdict PASS (see optimization/evaluation-runtime-evidence.json); add unit regression test.
- **Evidence:** `benchmark/evidence/qwen38/optimization/evaluation-runtime-evidence.json`

### D-002 — high — ENR native Qwen3.8 generation throughput is far below Ollama/llama.cpp

- **What happened:** ENR native median 0.7 tok/s vs Ollama 14.61 tok/s and llama.cpp 4.83 tok/s on the same GGUF blob.
- **Where:** ENR native Qwen3.8 hybrid backend / provider routing
- **Cause:** ENR hybrid execution is substantially slower for this 27B dense model; routing Qwen3.8 through ENR native makes agent turns impractically slow.
- **Reproducible:** YES — direct backend probe
- **Competing implementations:** Ollama and llama.cpp complete the same backend probes at higher throughput.
- **Smallest improvement:** Prefer Ollama/llama.cpp for Qwen3.8 agent execution or optimize ENR hybrid execution; document runtime recommendation.
- **Verification:** Repeat backend probe and a task-level run on the selected backend.
- **Evidence:** `benchmark/evidence/qwen38/backends/backend-comparison.json`

### D-003 — high — ENR native tool-call generation/continuation failed

- **What happened:** error={"error":"Model 'sha256-f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d' does not support tools (local ENR models are text-only)"}
- **Where:** ENR native tools endpoint
- **Cause:** Backend rejected tool-calling capability or model output did not produce a valid tool call.
- **Reproducible:** YES
- **Competing implementations:** Compare with other backends
- **Smallest improvement:** Use a tool-capable backend/protocol for Qwen3.8 or implement tool-calling in the backend.
- **Verification:** Repeat tool-calling and continuation probes.
- **Evidence:** `benchmark/evidence/qwen38/backends/enr.json`

### D-006 — high — qwen3.8:latest without explicit num_ctx truncates long prompts

- **What happened:** Approx 6000-token prompt evaluated 2050 prompt tokens and missed marker in default tag; prompt_tokens=2050 success=False.
- **Where:** Ollama default context for qwen3.8:latest / EVO-Code OllamaProvider
- **Cause:** Ollama default tag has no num_ctx; EVO-Code reports native context metadata and does not send an explicit num_ctx option, so long prompts can be silently truncated.
- **Reproducible:** YES — controlled context experiment
- **Competing implementations:** Explicit 32K alias passed; EVO-Code should enforce/configure context explicitly.
- **Smallest improvement:** Use explicit 32K alias or add provider num_ctx configuration support and propagate effective context to ContextBudget.
- **Verification:** Context experiment passes for configured tag; add regression test for configured num_ctx.
- **Evidence:** `benchmark/evidence/qwen38/config/context-window.json`

### D-010 — medium — Qwen3.8 actual prompt tokens exceeded EVO-Code token estimate

- **What happened:** qwen38-evo-code-java-multimodule-r1: provider prompt tokens 11538 vs estimated 7780 (48.3% higher).
- **Where:** ContextEngine token budget heuristic
- **Cause:** 4-chars/token heuristic can underestimate Qwen3.8 tokenization on code/tool output, reducing effective safety margin.
- **Reproducible:** YES — usage event evidence
- **Competing implementations:** Tokenizer-aware providers report actual prompt tokens.
- **Smallest improvement:** Calibrate/estimate with the model tokenizer or a conservative Qwen-specific ratio.
- **Verification:** Compare estimated vs provider prompt tokens on repeated runs.
- **Evidence:** `benchmark/evidence/qwen38/runs/`

## Architecture assessment

Architecture score for the Qwen3.8 profile is computed from current non-stale source findings plus measured Qwen3.8 provider/context findings (ARCH-Q1..Q3); legacy MIMO-specific findings are excluded.

### Strengths

- Single authoritative ToolEngine with audit/event integration and path containment helper.
- Single ExecutionService owning process lifecycle, bounded output capture and tree cancellation.
- Clear bundle separation: core/config/repositories/harness/server/ui and manual OSGi service registry.
- Existing deterministic verification store and independent evaluation hooks.
- Rich Java/JDT/PDE tool catalog (26 registered tools in live server).

### Boundary / security assessment

EVO-Code isolation is evaluated live in SANDBOX_EVALUATION.md. In this run all live isolation/security checks passed (path/symlink confinement, secret env stripping, outside-workspace read blocked, localhost network blocked, timeout process-tree cleanup); source inspection reports ProcessSandbox/SandboxLauncher with Landlock. Functional fixture success is still not treated as a universal OS security proof, but no security-category check failed in this run.

