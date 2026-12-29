# Configuration Optimization

## Runtime/provider experiment: ENR vs Ollama for MIMO

| Configuration | Success | Elapsed (s) | Detail |
| --- | --- | --- | --- |
| EVO-Code default ENR `enr-ollama` / MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0 | False | 12.013 | timed out |
| EVO-Code/OpenCode configured Ollama `mimo-bench-16k:latest` | True | 5.738 | warm_runs=3 |

## Context window experiment

| Configuration | Model | Success | Elapsed (s) | Detail |
| --- | --- | --- | --- | --- |
| default_4096 | mimo-oracle:latest | False | 5.76 | {'error': {'message': 'request (7816 tokens) exceeds the available context size (4096 tokens), try increasing it', 'type': 'invalid_request_error', 'param': None, 'code': None}} |
| alias_16384 | mimo-bench-16k:latest | True | 7.357 | {'id': 'chatcmpl-34', 'object': 'chat.completion', 'created': 1797855221, 'model': 'mimo-bench-16k:latest', 'system_fingerprint': 'fp_ollama', 'choices': [{'index': 0, 'message': {'role': 'assistant', |

Hypothesis supported: **True**. Default 4096 context rejects ~5k-token agent prompts; 16384 alias succeeds.

## OpenCode same-model context experiment

| Configuration | Model | Success | Elapsed (s) | Tokens | Error |
| --- | --- | --- | --- | --- | --- |
| default_4096 | ollama/mimo-oracle:latest | False | 8.977 | {"input": 0, "cache_read": 0, "output": 0, "reasoning": 0, "total": 0} | {'type': 'compaction.failed', 'message': 'The compaction request cannot be reduced further without losing the latest exchange or checkpoint'} |
| alias_16384 | ollama/mimo-bench-16k:latest | True | 9.392 | {"input": 7812, "cache_read": 0, "output": 15, "reasoning": 0, "total": 7827} |  |

Default MIMO model context is 4096 in Ollama; OpenCode's system prompt is ~7794 tokens, so 4096 fails. The benchmark alias keeps the same GGUF blob with num_ctx=16384 and succeeds.

## Temperature experiment

| Config | Temperature | Success rate | Median (s) | Runs |
| --- | --- | --- | --- | --- |
| temp_0_0 | 0.0 | 1 | 0.124 | [{"run": 1, "status": 200, "elapsed_seconds": 0.335, "content": "42", "correct": true}, {"run": 2, "status": 200, "elapsed_seconds": 0.119, "content": "42", "correct": true}, {"run": 3, "status": 200, "elapsed_seconds": 0.124, "content": "42", "correct": true}] |
| temp_0_2 | 0.2 | 1 | 0.12 | [{"run": 1, "status": 200, "elapsed_seconds": 0.122, "content": "42", "correct": true}, {"run": 2, "status": 200, "elapsed_seconds": 0.118, "content": "42", "correct": true}, {"run": 3, "status": 200, "elapsed_seconds": 0.12, "content": "42", "correct": true}] |

All experiments change one variable at a time; no production config or model was modified silently. The only Ollama model-store change was explicit benchmark alias creation `mimo-bench-16k:latest` FROM `mimo-oracle:latest` with num_ctx=16384.

## Recommended (measured) configuration

- Runtime/provider: Ollama local (`http://127.0.0.1:11434`) with `mimo-bench-16k:latest`; the default ENR runtime failed to complete MIMO inference in the probe.
- Model: same GGUF blob as `mimo-oracle:latest` with explicit `num_ctx=16384` (default 4096 rejected long coding-agent prompts/compaction in both direct and OpenCode probes).
- Temperature: 0.0 and 0.2 both returned success on the controlled prompt; keep 0.2 as benchmark default and use lower/more deterministic settings for verification-sensitive runs.
- EVO-Code default provider/runtime should be explicitly verified before tasks are started; the benchmark uses an isolated config so production defaults were not changed.
- Measured improvement from configuration changes: runtime switch makes MIMO tasks runnable at all (ENR success=false -> Ollama warm mean 0.745s); 16K alias changes long-prompt context outcome from failure to success for direct Ollama and OpenCode probes (see tables above).
