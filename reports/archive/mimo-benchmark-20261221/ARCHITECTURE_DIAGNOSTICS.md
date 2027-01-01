# Architecture Diagnostics

Source root inspected: `/tmp/opencode/evo-bench/workspace-base` (isolated baseline copy; production repo untouched).

| Metric | Value |
| --- | --- |
| source_root | /tmp/opencode/evo-bench/workspace-base |
| java_files | 325 |
| java_loc | 49169 |
| modules | 12 |
| module_dirs | ["eu.kalafatic.evocode.cli", "eu.kalafatic.evocode.client", "eu.kalafatic.evocode.config", "eu.kalafatic.evocode.core", "eu.kalafatic.evocode.harness", "eu.kalafatic.evocode.java.tooling", "eu.kalafatic.evocode.persistence", "eu.kalafatic.evocode.repositories", "eu.kalafatic.evocode.server", "eu.kalafatic.evocode.ui", "eu.kalafatic.evocode.ui.inference", "org.slf4j.nop"] |
| interfaces | 72 |
| records | 127 |
| enums | 29 |
| test_files | 105 |
| todo_markers | 0 |
| synchronized_occurrences | 63 |
| packages | 61 |
| duplicate_class_name_candidates | 10 |
| high_fanout_method_name_candidates | 2 |
| provider_adapters | {"OllamaProvider.java": {"lines": 392, "uses_shared_http_support": true, "has_sse_parser": true, "has_timeout": true, "has_retry": true}, "OpenAiCompatibleProvider.java": {"lines": 407, "uses_shared_http_support": true, "has_sse_parser": true, "has_timeout": true, "has_retry": true}, "EnrProvider.java": {"lines": 410, "uses_shared_http_support": true, "has_sse_parser": true, "has_timeout": true, "has_retry": false}} |
| shared_http_support | {"shared_http_support_present": true, "shared_http_support_lines": 447, "shared_http_support_has_retry": true} |
| protocol_parser_strict_with_abort | True |
| server_uses_session_transition | True |
| agent_loop_max_iterations | 40 |
| history_max_messages | 40 |
| context_token_budgeting | False |
| default_sanitized_env_keys | ["OPENAI_API_KEY", "ANTHROPIC_API_KEY", "GITHUB_TOKEN", "GH_TOKEN", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN", "NPM_TOKEN", "NUGET_API_KEY", "GOOGLE_API_KEY", "GOOGLE_APPLICATION_CREDENTIALS"] |
| deepseek_key_sanitized | False |

## Findings

### ARCH-01 — Shell environment sanitization is a fixed deny-list missing DEEPSEEK_API_KEY

- Severity: **critical**; category: `SANDBOX_FAILURE`
- Evidence: ExecutionService.SANITIZED_ENV_KEYS=OPENAI_API_KEY, ANTHROPIC_API_KEY, GITHUB_TOKEN, GH_TOKEN, AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY, AWS_SESSION_TOKEN, NPM_TOKEN, NUGET_API_KEY, GOOGLE_API_KEY, GOOGLE_APPLICATION_CREDENTIALS; DEEPSEEK_API_KEY included=False; wildcard/pattern sanitization=False. Live sandbox test observed canary value leaking to shell tool.
- Impact: Secrets present in the server process environment are readable by agent shell commands.
- Affected component: `plugins/eu.kalafatic.evocode.harness/.../ExecutionService.java`
- Proposed improvement: Replace static deny-list with deny-list plus suffix/pattern filtering (_KEY, _TOKEN, _SECRET, _PASSWORD) and explicit DEEPSEEK_API_KEY coverage.
- Verification: targeted tests + repeat benchmark; see roadmap.

### ARCH-02 — DeterministicVerifier fails a session if any historical build/test run failed

- Severity: **high**; category: `IMPLEMENTATION_FAILURE`
- Evidence: DeterministicVerifier contains `if (!failures.isEmpty())`=True; it returns FAIL before checking later successful retries. Live java-bugfix run: initial test failed, agent fixed source, final test passed, session still ended FAILED.
- Impact: Retry-then-success workflows are falsely marked failed and cannot reach COMPLETED.
- Affected component: `plugins/eu.kalafatic.evocode.harness/.../DeterministicVerifier.java`
- Proposed improvement: Evaluate latest verdict per (kind, command) group so a later successful verification supersedes an earlier failed attempt.
- Verification: targeted tests + repeat benchmark; see roadmap.

### ARCH-03 — Default ENR runtime cannot execute MIMO hybrid model

- Severity: **high**; category: `PROVIDER_FAILURE`
- Evidence: EVO-Code default runtime enr-ollama at 127.0.0.1:28780 with model MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0 timed out; ENR log shows NoClassDefFoundError ai/enr/inference/GatedDeltaNet / missing ArchitectureDescriptor$HyperConnectionSpec. Ollama runtime with same model weights succeeds.
- Impact: Default configuration is unusable for MIMO inference; EVO-Code tasks cannot start until runtime is switched.
- Affected component: `runtime configuration / ENR integration`
- Proposed improvement: Use Ollama runtime with MIMO benchmark alias (or fix ENR hybrid architecture support).
- Verification: targeted tests + repeat benchmark; see roadmap.

### ARCH-04 — Context management lacks token budgeting/compression and uses char caps

- Severity: **medium**; category: `CONTEXT_FAILURE`
- Evidence: ContextEngine MAX_HISTORY_MESSAGES=40; fixed 2000-char per-message truncation=True; token budget/tokenizer references=False. Tool output caps are character-based (ExecutionService.DEFAULT_MAX_OUTPUT_CHARS=262144, ShellTool MAX_OUTPUT_CHARS=100000).
- Impact: Context can overflow 9B/16K models or waste budget; truncation can remove critical verification evidence.
- Affected component: `ContextEngine / ToolCallingAgentLoop`
- Proposed improvement: Add model-aware token accounting and bounded summarization using the selected model context limit.
- Verification: targeted tests + repeat benchmark; see roadmap.

### ARCH-05 — Tool-call protocol parser accepts strict JSON only; malformed local-model tool outputs abort sessions

- Severity: **high**; category: `MODEL_FAILURE`
- Evidence: ToolCallingAgentLoop contains strict action classification (classifyAction=True, MALFORMED_TOOL=True, MAX_PROTOCOL_ERRORS=True) and aborts after repeated protocol errors. Provider HTTP/SSE/retry transport is shared via HttpLlmSupport (447 lines, retry=True); the fragility is in tool-call action parsing, not provider transport. Benchmark task runs recorded MIMO emitting XML or hybrid JSON/XML tool calls, causing protocol-error session failures.
- Impact: Local 9B models that drift in tool-call formatting fail tasks despite valid coding capability; acceptance drops without code change.
- Affected component: `plugins/eu.kalafatic.evocode.harness/.../orchestration/ToolCallingAgentLoop.java`
- Proposed improvement: Add schema-validated tolerant extraction for XML/hybrid tool-call encodings with bounded recovery; preserve explicit rejection for unsafe/invalid inputs and add parser regression tests.
- Verification: targeted tests + repeat benchmark; see roadmap.

### ARCH-06 — No OS-level sandbox/container boundary for tool execution

- Severity: **medium**; category: `SANDBOX_FAILURE`
- Evidence: ShellTool executes /bin/bash -c directly with cwd=workspace and ProcessBuilder; command can read absolute/host paths and open localhost sockets; ExecutionService documents process-tree cancellation only.
- Impact: Functional workspace containment only; not a security boundary against malicious prompts/code.
- Affected component: `ShellTool / ExecutionService`
- Proposed improvement: Add OS sandbox profile (bubblewrap/namespaces/cgroups) or explicit documented trust boundary and network/filesystem allow-list.
- Verification: targeted tests + repeat benchmark; see roadmap.

## Automated architecture score

Severity-penalty score: **0.4** (basis: EVO-Code source-inspection severity penalty; OpenCode source not audited (N/A)).
