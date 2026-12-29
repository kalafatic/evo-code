# Competitive Comparison — Qwen3.8 27B Dense

Generated: 2026-12-27T20:46:43.294102+00:00

## Comparison discipline

- **Same-model / same-backend primary:** EVO-Code vs OpenCode using the exact Qwen3.8 GGUF artifact via Ollama `qwen3.8-bench-32k:latest` (32K, temperature 0.2). OpenCode uses a clean stock isolated config, not inherited user agents.
- **Same-model / different-backend:** Ollama vs ENR native vs llama.cpp direct probes on the same artifact.
- **Reference systems:** Aider CLI is installed but was not benchmarked with Qwen3.8; Claude Code and Codex CLIs are unavailable. No competitor capability/score is invented.
- Measured vs documented is distinguished by the basis text in each cell; unmeasured cells are NOT_TESTED, not PASS.

## Capability matrix

| Capability | EVO-Code + Qwen3.8 | OpenCode + Qwen3.8 | Codex | Claude Code | Other reference |
|---|---|---|---|---|---|
| Repository exploration | PASS — measured 15/15 live checks | PASS — observed tool events in agent runs OR task acceptance | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| File operations | PASS — measured live read/write/edit checks | PASS — observed tool events / accepted file-modifying tasks | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Terminal execution | PASS — measured live shell/build/test checks | PASS — observed shell tool events; no direct tool matrix measured | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Tool orchestration | PASS — measured search→read→edit→build workflow | PASS — observed tool events + task acceptance; not a direct tool matrix | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| MCP integration | NOT_TESTED — no MCP server configured in benchmark environment | NOT_TESTED — not configured/measured for either system | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Sandbox isolation | PASS — measured 15/15 checks; functional vs OS boundary | NOT_TESTED — no independent sandbox fixture executed for OpenCode | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Context management | PARTIAL — source inspection: token-aware budget present; Qwen3.8 default-tag context truncation measured in experiment | NOT_TESTED — no direct OpenCode context-budget probe; stock config limit set 32K | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Architecture analysis | PASS — source inspection: 12 bundles, 3 findings | NOT_TESTED — binary reference; no source inspection performed | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Java development | PASS — measured hidden acceptance on Java Maven fixtures | PASS — measured hidden acceptance on Java Maven fixtures | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Multi-module development | PASS — measured hidden acceptance on core+app fixture | PASS — measured hidden acceptance on core+app fixture | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Test generation | PASS — measured testgen + mutation checks | PASS — measured testgen + mutation checks | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Regression diagnosis | PASS — measured bugfix runs with failing test + hidden acceptance | PASS — measured bugfix runs | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Autonomous recovery | PASS — measured bugfix acceptance; approval policy may require human review | PASS — measured bugfix recovery | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |
| Concurrent execution | PASS — measured 5 concurrent shell executions | NOT_TESTED — not measured directly | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — CLI unavailable in environment | NOT_TESTED — Aider CLI present; not benchmarked with Qwen3.8 |

## Domain score comparison (measured coverage only)

| Domain | EVO-Code | OpenCode | Basis |
|---|---|---|---|
| programming_correctness | 1 | 1 | hidden acceptance rate on Java bugfix/feature/multimodule tasks |
| architecture | 0.8 | N/A | source inspection for EVO-Code; OpenCode not inspected |
| tools | 1 | 1 | EVO-Code live tool matrix; OpenCode observed tool events only |
| sandbox_execution | 1 | N/A | EVO-Code live isolation/security/execution checks; OpenCode not tested |
| testing | 1 | 1 | testgen + mutation detection + tests-added scoring |
| autonomous_engineering | 0.7 | 0.95 | acceptance completion (0.7) + API completion (0.3); EVO-Code approval state counted |
| performance_efficiency | 1 | 0.532 | accepted tasks per wall-clock hour (EVO 13.947, OpenCode 7.4229) normalized to best |

- **EVO-Code overall:** 0.94 across weights 1.0 (missing: none).
- **OpenCode overall:** 0.926 across measured weights 0.7 (missing: architecture, sandbox_execution). Do not compare the two weighted totals as if coverage were equal.

## Notes on individual competitors

- **OpenCode:** task-level evidence and observed tool events are from actual Qwen3.8 runs; sandbox, architecture source inspection, context-budget probes and direct tool matrix were not independently executed, so these remain NOT_TESTED.
- **Aider:** CLI present (`/home/petr/.local/bin/aider`); not configured/executed with Qwen3.8 in this pass.
- **Claude Code / OpenAI Codex:** CLI unavailable; no assessment attempted.
- **EVO-Code:** tools/sandbox/architecture evaluated directly against the isolated baseline product/source; programming/testing/autonomous evaluated with Qwen3.8 on isolated fixtures.

## Raw comparison CSV

See `comparison.csv` for the machine-readable matrix and measured scores.
