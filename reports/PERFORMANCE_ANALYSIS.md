# Performance Analysis — Qwen3.8 and EVO-Code

Generated: 2026-12-27T20:46:43.294102+00:00

Performance is reported separately from engineering correctness; inference speed is not treated as engineering productivity.

## Backend model latency/throughput (same Qwen3.8 GGUF blob)

| Backend | Version | Loaded | Cold (s) | Warm median (s) | Warm min/max (s) | Median tok/s | tok/s min/max | TTFT (s) | GPU used (MiB) |
|---|---|---|---|---|---|---|---|---|---|
| Ollama | 0.40.16 | PASS | 11.157 | 4.066 | 3.959/4.708 | 14.61 | 14.59/14.66 | 0.979 | 14993 |
| ENR native | 2.6.12-SNAPSHOT | PASS | 6.928 | 14.031 | 13.947/14.247 | 0.7 | 0.69/0.71 | 2.469 | 13063 |
| llama.cpp | b10618-eb25b7263 | PASS | 0.863 | 11.143 | 10.41/11.258 | 4.83 | 4.68/5.01 | 0.979 | 14497 |

## Tool and sandbox performance

| Metric | Value |
|---|---|
| Tool median latency (s) | 0.0598 |
| Tool min/max latency (s) | 0 / 3.1441 |
| Sandbox server startup (s) | 2.547 |
| Workspace create (s) | 0.0248 |
| Shell startup (s) | 0.243 |
| Concurrent shell ×5 (s) | 0.2391 |

## Agent task time, tool calls and tokens

| Agent | Task | Runs | Mean elapsed (s) | Mean tool calls | Mean tokens | Total tokens sample |
|---|---|---|---|---|---|---|
| evo-code | java-bugfix | 3 | 160.617 | 10.667 | 73048.333 | 65480, 90745, 62920 |
| evo-code | java-feature | 1 | 169.685 | 8 | 45021 | 45021 |
| evo-code | java-multimodule | 1 | 525.819 | 16 | 89797 | 89797 |
| evo-code | java-testgen | 1 | 371.367 | 8 | 52359 | 52359 |
| opencode | java-bugfix | 3 | 326.881 | 11 | 95390.333 | 103048, 92398, 90725 |
| opencode | java-feature | 1 | 305.068 | 8 | 86722 | 86722 |
| opencode | java-multimodule | 1 | 724.119 | 14 | 97921 | 97921 |
| opencode | java-testgen | 1 | 900.065 | 10 | 86877 | 86877 |

## Task-level token accounting

- EVO-Code: extracts persisted `MODEL_USAGE_RECORDED` session events when available (`prompt_tokens_reported`, `completion_tokens_reported`, `reasoning_tokens_reported`, estimates). If absent, reported as N/A — never fabricated.
- OpenCode: tokens from `step_finish` events (`input`, `output`, `reasoning`, `cache.read`).

## Resource observations

- Baseline/final GPU used (MiB): 271 → 271.
- Backend memory snapshot: `{"Ollama": {"gpu_used_mib": 14993.0, "rss_mib": null}, "ENR native": {"gpu_used_mib": 13063.0, "rss_mib": 4146.9}, "llama.cpp": {"gpu_used_mib": 14497.0, "rss_mib": 5258.6}}`.
- Sandbox server resource stats: `{"pid": 2438494, "rss_kb": 315084, "cpu_ticks": 1300, "threads": 99}`.

## Inference vs engineering productivity

- Performance/efficiency basis: accepted tasks per wall-clock hour (EVO 13.947, OpenCode 7.4229) normalized to best. Accepted-task counts and raw timing/token data are preserved in raw-results.json.
- Backend performance differences are isolated from model capability by using the exact same Qwen3.8 artifact with identical prompts and tool schemas.
