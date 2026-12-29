# Qwen3.8 27B Dense — Inference Backend Comparison

Generated: 2026-12-27T20:46:43.294102+00:00

## Model identity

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

The exact same GGUF blob path/SHA-256 was used for all direct backend probes. No conversion, re-quantization, model substitution or silent fallback was performed.

## Functional matrix

| Capability | Ollama | ENR native | llama.cpp |
|---|---|---|---|
| Backend available / loaded | PASS | PASS | PASS |
| Basic chat | PASS | PASS | PASS |
| System message obeyed | PASS | PASS | PASS |
| Reasoning present | PASS | PASS | PASS |
| Reasoning answer correct | PASS | FAIL | PASS |
| Deterministic pair identical | PASS | PASS | PASS |
| Termination / EOS | PASS | PASS | PASS |
| Streaming | PASS | PASS | PASS |
| Structured JSON | PASS | FAIL | FAIL |
| Tool-call generation valid | PASS | FAIL | PASS |
| Tool-call continuation | PASS | FAIL | PASS |
| Long context marker (Ollama/llama ~4K; ENR 256-token target) | PASS | PASS | PASS |
| Long-context prompt tokens | 5228 | 368 | 5228 |

## Performance matrix

| Backend | Cold (s) | Warm median (s) | Median tok/s | Streaming TTFT (s) | Long-context time (s) | GPU used (MiB) | RSS (MiB) |
|---|---|---|---|---|---|---|---|
| Ollama | 11.157 | 4.066 | 14.61 | 0.979 | 14.278 | 14993 | N/A |
| ENR native | 6.928 | 14.031 | 0.7 | 2.469 | 25.412 | 13063 | 4146.9 |
| llama.cpp | 0.863 | 11.143 | 4.83 | 0.979 | 11.027 | 14497 | 5258.6 |

## Raw errors / diagnostics

- **Ollama:** model=`qwen3.8-bench-32k:latest`, endpoint=`http://127.0.0.1:11434`, version=`0.40.16`, error=``
- **ENR native:** model=`/usr/share/ollama/.ollama/models/blobs/sha256-f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d`, endpoint=`http://127.0.0.1:28791`, version=`2.6.12-SNAPSHOT`, error=``
- **llama.cpp:** model=`/usr/share/ollama/.ollama/models/blobs/sha256-f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d`, endpoint=`http://127.0.0.1:28910`, version=`b10618-eb25b7263`, error=``

## Backend verdict

- **Best measured generation throughput:** Ollama 14.61 tok/s; llama.cpp 4.83 tok/s; ENR native 0.7 tok/s.
- Functional compatibility was verified separately from speed; a provider that cannot complete required functions is NOT counted as usable for that capability even if it loads.
- ENR native completes Qwen3.8 loading and inference on the current build, but its hybrid execution is substantially slower on this 27B dense model; Ollama/llama.cpp are the measured preferable execution engines where their functional checks pass.
- Context caveat: Ollama `qwen3.8:latest` without explicit num_ctx truncated a ~6K prompt in the context experiment; use `qwen3.8-bench-32k:latest` or explicit provider num_ctx configuration.
- Probe-budget caveats: ENR native was probed with short-generation budgets (32-token reasoning cap, 256-target long-context prompt) because its generation rate is ~0.7 tok/s; ENR reasoning answer FAIL reflects the 32-token cap being exhausted by thinking, and ENR long-context PASS is at 368 prompt tokens, not the ~5.2K prompt used for Ollama/llama.cpp.
- Engine tuning note: Ollama's bundled runner used the model's MTP/draft default (draft_num_predict 4); llama.cpp was started with the documented server flags (`--jinja --ctx-size 32768 --parallel 1 --cache-ram 0`, no speculative draft). Throughput differences reflect both engine implementation and configuration; the exact commands and raw probes are preserved in evidence.
- Structured-output caveat: ENR and llama.cpp returned JSON inside Markdown code fences for the strict JSON probe; strict JSON parsing failed although the inner object was semantically valid.
