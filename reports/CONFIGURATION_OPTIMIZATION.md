# Configuration Optimization — Qwen3.8 / EVO-Code

Generated: 2026-12-27T20:46:43.294102+00:00

All model/backend comparisons keep the model artifact and backend constant where harness configuration is changed. Controlled experiments change one variable at a time; results are preserved in `benchmark/evidence/qwen38/config/`.

## Experiment 1 — Context window / Ollama tag

Prompt length: 42169 chars (~6000 tokens target); marker placed at the beginning and question at the end.

| Model tag (same GGUF blob) | Prompt tokens evaluated | Marker found | Elapsed (s) | Done reason | Result |
|---|---|---|---|---|---|
| qwen3.8:latest | 2050 | FAIL | 13.931 | stop | FAIL |
| qwen3.8-8k:latest | 6354 | PASS | 21.796 | stop | PASS |
| qwen3.8-16k:latest | 6354 | PASS | 25.465 | stop | PASS |
| qwen3.8-bench-32k:latest | 6354 | PASS | 25.389 | stop | PASS |

Conclusion: explicit num_ctx tags/configuration are required; `qwen3.8:latest` default context truncates long prompts even though the GGUF native context is 262144. The benchmark alias `qwen3.8-bench-32k:latest` uses the same model layer with num_ctx=32768 and temperature=0.2.

## Experiment 2 — EVO-Code reasoning configuration

Single-variable experiment on the same java-bugfix fixture via isolated EVO-Code runtime configuration (`reasoning` key).

| Reasoning mode | Acceptance | Hidden | Maven | State | Elapsed (s) | Tool calls | Token usage | Evidence |
|---|---|---|---|---|---|---|---|---|
| default | PASS | PASS | PASS | WAITING_FOR_APPROVAL | 183.934 | 11 | {"iterations": 10, "prompt_tokens_reported": 64361, "completion_tokens_reported": 939, "reasoning_tokens_reported": 180, "estimated_prompt_tokens_total": 35006, "estimated_prompt_t… | qwen38-evo-code-java-bugfix-r1.json |
| disabled | PASS | PASS | PASS | FAILED | 162.699 | 10 | {"iterations": 8, "prompt_tokens_reported": 53321, "completion_tokens_reported": 403, "reasoning_tokens_reported": 0, "estimated_prompt_tokens_total": 29859, "estimated_prompt_toke… | qwen38-evo-code-java-bugfix-reasoning-disabled.json |

Reasoning note: `disabled` reduced latency and token use (403 vs 939 completion tokens) and retained independent acceptance, but its session ended FAILED due a provider/tool-format error in that run (see `qwen38-evo-code-java-bugfix-reasoning-disabled.json`); default medium is therefore the measured safe correctness setting.

## EVO-Code isolated source optimization

- **Workspace:** `/tmp/opencode/qwen38-bench/workspace-optimized`
- **Changed files:** `["plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/OllamaProvider.java", "tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/config/OllamaProviderContextConfigTest.java", "plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/evaluation/EvaluationEngine.java"]`
- **Patch:** `/home/petr/git/evo-code-221126/benchmark/evidence/qwen38/optimization/isolated-fixes.patch`
- **Build:** success=PASS, elapsed=24.26 s
- **Regression tests:** `{"success": true, "returncode": 0, "elapsed_seconds": 26.75, "summary": {"tests_run": 25, "failures": 0, "errors": 0, "skipped": 0}, "log": "/home/petr/git/evo-code-221126/benchmark/evidence/qwen38/optimization/focused-tests.log"}`

### Before / after measurement

| State | Reported context length | Request num_ctx | Long task success | Prompt tokens | Elapsed (s) | Evidence |
|---|---|---|---|---|---|---|
| Baseline | 262144 | none (not sent) | FAIL | None | 15.116 | /home/petr/git/evo-code-221126/benchmark/evidence/qwen38/optimization/measured-before-after.json |
| Optimized isolated | 16384 | 16384 | PASS | 9480 | 122.301 | /home/petr/git/evo-code-221126/benchmark/evidence/qwen38/optimization/measured-before-after.json |

Measurement notes: Model qwen3.8:latest (no num_ctx tag); runtime configuration num_ctx=16384. Baseline reports native 262144 context and does not send num_ctx (Ollama loads default context 4096); optimized reports 16384 and sends options.num_ctx=16384.

## Best configuration observed

- **Model artifact:** Qwen3.8 27B Dense Q4_K_M, exact sha256:f5f1dd89...
- **Context:** explicit 32K context (alias `qwen3.8-bench-32k:latest`) or explicit provider num_ctx configuration; never rely on the unconfigured default tag for long prompts.
- **Reasoning:** default medium for correctness-critical coding; reduced/disabled reasoning only after task-level verification.
- **Backend:** Ollama/llama.cpp for speed on this hardware; ENR native is functionally capable on current build but far slower for Qwen3.8 dense hybrid execution.
- **Sampling:** temperature 0.2 (equalized via benchmark alias; OpenCode receives model default 0.2), top_p 0.95, top_k 20 inherited.
