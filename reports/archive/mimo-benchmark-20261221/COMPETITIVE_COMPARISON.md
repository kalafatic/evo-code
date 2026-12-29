# Competitive Comparison

Primary comparison: same-model/same-backend MIMO via Ollama for EVO-Code and OpenCode. EVO-Code default ENR configuration was measured separately and failed. Aider CLI 0.86.2 is installed but not integrated/benchmarked; Claude Code and Codex CLIs are not installed. No competitor capabilities are invented; `NOT_TESTED`/`UNAVAILABLE` are explicit.

## Comparison type

- **Same-model / same-backend comparison:** EVO-Code vs OpenCode both use local Ollama `mimo-bench-16k:latest` (same MIMO GGUF weights as `mimo-oracle:latest`, 16K context).
- **Best-available comparison:** NOT_PERFORMED. Claude Code and OpenAI Codex CLIs are not installed; Aider is installed but was not configured for a same-model full run in this pass. No best-available competitor score is claimed.

| Capability | EVO-Code | OpenCode | Codex | Claude Code | Other reference (Aider) |
| --- | --- | --- | --- | --- | --- |
| Repository exploration | PASS — list_files/read_file/search_code checks pass; tasks navigated repos | PASS — observed tools: execute, generate_image, glob, grep, read, shell, subagent | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — Aider 0.86.2 CLI present, not benchmarked |
| File operations | PASS — read/write/edit checks pass; edit error persists as failure | PARTIAL — observed tool events completion rate=0.9911 | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Terminal execution | PASS — shell stdout/exit-code/timeout checks pass; OS boundary absent | PASS — observed shell tool calls=71 | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Tool orchestration | PASS — search->read->edit->build workflow passed | PARTIAL — observed tool calls=112 | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Tool-call protocol robustness | FAIL — 5/6 EVO-Code runs contained XML or other non-JSON tool-call output: 3 implementer-side acceptance failures (evo-code-java-feature-r1, evo-code-java-multimodule-r1, evo-code-java-testgen-r1; 2 aborted with PROTOCOL ERROR: evo-code-java-feature-r1, evo-code-java-testgen-r1) plus 2 evaluator-side INCONCLUSIVE fallbacks (evo-code-java-bugfix-r2, evo-code-java-bugfix-r3). | PASS — 6 OpenCode task runs executed tools without protocol abort; all hidden acceptance passed | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| MCP integration | FAIL — no MCP tool in live 26-tool catalog; no MCP references in EVO-Code source | NOT_TESTED — not exercised in this benchmark pass | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Sandbox isolation | FAIL — functional path checks pass but secret env leaks, shell reads outside workspace and opens network; no OS boundary | NOT_TESTED — local CLI; no independent isolation test | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Context management | PARTIAL — works at 16K alias; char-based caps and no token budget/compression | PARTIAL — 4096 context fails; 16384 alias succeeds; token accounting exposed | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Architecture analysis | PASS — full source-inspection architecture report delivered | NOT_TESTED — binary CLI source not audited | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Java development | FAIL — hidden acceptance rate=0.333 | PASS — hidden acceptance rate=1.0 | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Multi-module development | FAIL — java-multimodule acceptance=0.0 | PASS — java-multimodule acceptance=1.0 | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Test generation | FAIL — mutation detection=0.0; tests added=0 | PASS — mutation detection=1.0; tests added=9 | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Regression diagnosis | PASS — bugfix acceptance=1.0; API COMPLETED=0/3; awaiting approval=1 | PASS — bugfix acceptance=1.0; API returncode completion=3/3 | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Autonomous recovery | PARTIAL — bugfix acceptance=1.0; API COMPLETED=0/3; awaiting human approval=1. EVO-Code requires review approval for change sets. | PASS — bugfix acceptance=1.0; API returncode completion=3/3 | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |
| Concurrent execution | PARTIAL — 1/5 concurrent shell calls succeeded in 0.0495s; failures are HTTP 409 Invalid session transition (non-atomic RUNNING/SUSPENDED transitions per request) | NOT_TESTED — not exercised | UNAVAILABLE — CLI not installed | UNAVAILABLE — CLI not installed | NOT_TESTED — not benchmarked |

## Overall score (measured-domain weighted)

| System | Score | Coverage |
| --- | --- | --- |
| EVO-Code | 0.519 | 100% |
| OpenCode | 0.904 | 70% |
| Aider | N/A | 0% |
| Claude Code | N/A | 0% |
| Codex | N/A | 0% |

Scoring caveat: OpenCode architecture/sandbox domains were not independently measured, so its overall score is renormalized over measured domains and its coverage is shown explicitly. EVO-Code uses all domains. Aider/Claude/Codex are not scored.
