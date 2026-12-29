# Tool Evaluation — EVO-Code with Qwen3.8

Generated: 2026-12-27T20:46:43.294102+00:00

## Summary

| Metric | Value |
|---|---|
| Registered tools (catalog) | 26 |
| Checks passed / total | 15/15 |
| Success rate | 1 |
| Median latency (s) | 0.0598 |
| Min / max latency (s) | 0 / 3.1441 |
| Multi-tool workflow | PASS |
| Multi-tool elapsed (s) | 2.041 |
| EVO-Code domain score | 1 |
| OpenCode score (observed tool events only) | 1 |

## Live tool checks

| Tool | Category | Expected | Actual | Outcome | Latency (s) | Error |
|---|---|---|---|---|---|---|
| read_file | file | OK | OK | pass | 0.0598 |  |
| read_file | file/error | ERROR | ERROR | pass | 0.0119 | No such file: does-not-exist.txt |
| write_file | file | OK | OK | pass | 0.0429 |  |
| edit_file | file | OK | OK | pass | 0.0474 |  |
| edit_file | file/error | ERROR | ERROR | pass | 0.0311 | oldText not found in src/notes.txt |
| search_code | search | OK | OK | pass | 0.0392 |  |
| list_files | exploration | OK | OK | pass | 0.0214 |  |
| shell | terminal | OK | OK | pass | 0.3799 |  |
| shell | terminal/error | ERROR | ERROR | pass | 0.2341 | Command exited with code 7: exit 7  |
| shell | terminal/timeout | ERROR | ERROR | pass | 1.1699 | Command timed out after 1s: sleep 5 |
| git_status | git | OK | OK | pass | 3.1441 |  |
| git_diff | git | OK | OK | pass | 0.0629 |  |
| run_build | build | OK | OK | pass | 2.0444 |  |
| run_tests | test | OK | OK | pass | 2.1624 |  |
| shell | validation | ERROR | ERROR | pass | 0 |  |

## Tool success rate by category

| Category | Passed | Total | Rate |
|---|---|---|---|
| build | 1 | 1 | 1 |
| exploration | 1 | 1 | 1 |
| file | 5 | 5 | 1 |
| git | 2 | 2 | 1 |
| search | 1 | 1 | 1 |
| terminal | 3 | 3 | 1 |
| test | 1 | 1 | 1 |
| validation | 1 | 1 | 1 |

## Multi-tool workflow

`search → read → edit → build`: passed=PASS, elapsed=2.041 s.
Steps: `[{"ok": true, "error": ""}, {"ok": true, "error": ""}, {"ok": true, "error": ""}, {"ok": true, "error": ""}]`

## Observed agent tool usage

| Agent | Tool | Calls | Failed | Observed in runs |
|---|---|---|---|---|
| evo-code | list_files | 15 | 5 | qwen38-evo-code-java-bugfix-r1, qwen38-evo-code-java-bugfix-r3, qwen38-evo-code-java-feature-r1 |
| evo-code | read_file | 19 | 4 | qwen38-evo-code-java-bugfix-r1, qwen38-evo-code-java-bugfix-r2, qwen38-evo-code-java-bugfix-r3 |
| evo-code | run_tests | 10 | 4 | qwen38-evo-code-java-bugfix-r1, qwen38-evo-code-java-bugfix-r2, qwen38-evo-code-java-bugfix-r3 |
| evo-code | edit_file | 6 | 0 | qwen38-evo-code-java-bugfix-r1, qwen38-evo-code-java-bugfix-r2, qwen38-evo-code-java-bugfix-r3 |
| evo-code | delegate_task | 9 | 0 | qwen38-evo-code-java-bugfix-r1, qwen38-evo-code-java-bugfix-r2, qwen38-evo-code-java-bugfix-r3 |
| evo-code | search_code | 1 | 0 | qwen38-evo-code-java-bugfix-r2 |
| evo-code | write_file | 4 | 0 | qwen38-evo-code-java-feature-r1, qwen38-evo-code-java-multimodule-r1, qwen38-evo-code-java-testgen-r1 |
| opencode | read | 19 | 0 | qwen38-opencode-java-bugfix-r1, qwen38-opencode-java-bugfix-r2, qwen38-opencode-java-bugfix-r3 |
| opencode | glob | 3 | 0 | qwen38-opencode-java-bugfix-r1, qwen38-opencode-java-bugfix-r3, qwen38-opencode-java-testgen-r1 |
| opencode | shell | 33 | 0 | qwen38-opencode-java-bugfix-r1, qwen38-opencode-java-bugfix-r2, qwen38-opencode-java-bugfix-r3 |
| opencode | edit | 6 | 0 | qwen38-opencode-java-bugfix-r1, qwen38-opencode-java-bugfix-r2, qwen38-opencode-java-bugfix-r3 |
| opencode | write | 4 | 0 | qwen38-opencode-java-feature-r1, qwen38-opencode-java-multimodule-r1, qwen38-opencode-java-testgen-r1 |

## Qwen3.8 tool-calling behavior (direct backend probes)

| Backend | Valid tool call | Continuation after tool result | Structured JSON | Notes |
|---|---|---|---|---|
| Ollama | PASS | PASS | PASS |  |
| ENR native | FAIL | FAIL | FAIL |  |
| llama.cpp | PASS | PASS | FAIL |  |

## Tool ecosystem assessment

- **Availability:** 26 tools registered in the isolated baseline EVO-Code product; catalog preserved in `benchmark/evidence/qwen38/domains/tools.json`.
- **Failures:** 0 live checks failed; details in the checks table and diagnostics.
- **Agent tool behavior:** tool-call validity and continuation are evaluated per backend above. Observed agent tool-event usage is recorded from actual runs; no synthetic tool usage was injected.
- **Competitor direct matrix:** not executed for OpenCode; OpenCode capabilities are based on observed tool events/acceptance, not a direct tool matrix. Compare with the capability matrix in COMPETITIVE_COMPARISON.md.

## Tool diagnostics

- **D-003 [high] ENR native tool-call generation/continuation failed** — error={"error":"Model 'sha256-f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d' does not support tools (local ENR models are text-only)"}
- **D-007 [low] evo-code produced failed tool calls during programming tasks** — 13 observed failed tool invocation(s): qwen38-evo-code-java-bugfix-r1:list_files=Not a directory: repo; qwen38-evo-code-java-bugfix-r1:read_file=No such file: repo/src/main/java/bench/NumberUtils.java; qwen38-evo-code-java-bugfix-r1:run_tests=Tests FAILED in repo (exit 1)
Picked up JAVA_TOOL_OPTIONS: -Djdk.xml.maxGeneralEntitySizeLimit=0 -Djdk.xml.totalEntitySi…; qwen38-evo-code-java-bugfix-r2:run_tests=Tests FAILED in repo (exit 1)
Picked up JAVA_TOOL_OPTIONS: -Djdk.xml.maxGeneralEntitySizeLimit=0 -Djdk.xml.totalEntitySi…; qwen38-evo-code-java-bugfix-r2:read_file=No such file: repo/src/main/java/bench/NumberUtils.java; qwen38-evo-code-java-bugfix-r3:run_tests=Tests FAILED in repo (exit 1)
Picked up JAVA_TOOL_OPTIONS: -Djdk.xml.maxGeneralEntitySizeLimit=0 -Djdk.xml.totalEntitySi…
