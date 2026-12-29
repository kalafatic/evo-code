# Phase-2 Architecture Diagnostics

## Baseline EVO

- Findings: ARCH-01 (critical), ARCH-02 (high), ARCH-03 (high), ARCH-04 (medium), ARCH-05 (high), ARCH-06 (medium)
- Architecture fixes: `{"env_sanitization": false, "deterministic_verifier_retry": false, "token_aware_context_budget": false, "tolerant_tool_call_protocol": false, "os_level_sandbox": false, "session_concurrency_lock": false}`
- Source: `/tmp/opencode/evo-bench/workspace-base`; Java files=325; LOC=49169; tests=105

### ARCH-01 — Shell environment sanitization is a fixed deny-list missing DEEPSEEK_API_KEY

- Severity: critical
- Evidence: ExecutionService.SANITIZED_ENV_KEYS=OPENAI_API_KEY, ANTHROPIC_API_KEY, GITHUB_TOKEN, GH_TOKEN, AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY, AWS_SESSION_TOKEN, NPM_TOKEN, NUGET_API_KEY, GOOGLE_API_KEY, GOOGLE_APPLICATION_CREDENTIALS; DEEPSEEK_API_KEY included=False; wildcard/pattern sanitization=False. Live sandbox test observed canary value leaking to shell tool.
- Affected: plugins/eu.kalafatic.evocode.harness/.../ExecutionService.java
- Improvement: Replace static deny-list with deny-list plus suffix/pattern filtering (_API_KEY, _TOKEN, _SECRET, _PASSWORD) and explicit DEEPSEEK_API_KEY coverage.

### ARCH-02 — DeterministicVerifier fails a session if any historical build/test run failed

- Severity: high
- Evidence: DeterministicVerifier contains `if (!failures.isEmpty())`=True; it returns FAIL before checking later successful retries. Live java-bugfix run: initial test failed, agent fixed source, final test passed, session still ended FAILED.
- Affected: plugins/eu.kalafatic.evocode.harness/.../DeterministicVerifier.java
- Improvement: Evaluate latest verdict per (repository, kind, command) group so a later successful verification supersedes an earlier failed attempt.

### ARCH-03 — Default ENR runtime configuration remains a MIMO compatibility risk

- Severity: high
- Evidence: EVO-Code default runtime seed is ENR at 127.0.0.1:28780. Phase-1 production ENR process returned NoClassDefFoundError ai/enr/inference/GatedDeltaNet / missing ArchitectureDescriptor$HyperConnectionSpec because the long-running process used stale jars. Fresh ENR source/jars in an isolated runtime completed MIMO requests via EVO-Code EnrProvider; the production process still requires restart/replacement.
- Affected: runtime configuration / ENR process deployment
- Improvement: Run current ENR build/jars and restart the production ENR service; verify with EnrProvider live MIMO request before selecting ENR as default.

### ARCH-04 — Context management lacks token budgeting/compression and uses char caps

- Severity: medium
- Evidence: ContextEngine MAX_HISTORY_MESSAGES=40; fixed 2000-char per-message truncation=True; token budget/tokenizer references=False.
- Affected: ContextEngine / ToolCallingAgentLoop
- Improvement: Add model-aware token accounting and bounded summarization using the selected model context limit.

### ARCH-05 — Tool-call protocol parser accepts strict JSON only; malformed local-model tool outputs abort sessions

- Severity: high
- Evidence: ToolCallingAgentLoop strict action classification (classifyAction=True, MALFORMED_TOOL=True, MAX_PROTOCOL_ERRORS=True); ToolCallParser supports invoke/DSML only (parseMimoToolCalls=False, parseHybridJsonAction=False). Benchmark task runs recorded MIMO XML/hybrid tool calls causing protocol aborts.
- Affected: ToolCallingAgentLoop / ToolCallParser
- Improvement: Add schema-validated tolerant extraction for XML/hybrid tool-call encodings with bounded recovery and safe rejection.

### ARCH-06 — No OS-level sandbox/container boundary for tool execution

- Severity: medium
- Evidence: ExecutionService launches processes directly without an OS-enforced filesystem/network sandbox; shell can read outside workspace and open network sockets.
- Affected: ShellTool / ExecutionService
- Improvement: Add an OS-enforced sandbox profile with workspace-only write access and network denial; distinguish application and OS controls.

## Optimized EVO

- Findings: ARCH-03 (high)
- Architecture fixes: `{"env_sanitization": true, "deterministic_verifier_retry": true, "token_aware_context_budget": true, "tolerant_tool_call_protocol": true, "os_level_sandbox": true, "session_concurrency_lock": true}`
- Source: `/tmp/opencode/evo-bench/workspace-phase2`; Java files=327; LOC=50494; tests=108

### ARCH-03 — Default ENR runtime configuration remains a MIMO compatibility risk

- Severity: high
- Evidence: EVO-Code default runtime seed is ENR at 127.0.0.1:28780. Phase-1 production ENR process returned NoClassDefFoundError ai/enr/inference/GatedDeltaNet / missing ArchitectureDescriptor$HyperConnectionSpec because the long-running process used stale jars. Fresh ENR source/jars in an isolated runtime completed MIMO requests via EVO-Code EnrProvider; the production process still requires restart/replacement.
- Affected: runtime configuration / ENR process deployment
- Improvement: Run current ENR build/jars and restart the production ENR service; verify with EnrProvider live MIMO request before selecting ENR as default.
