# Qwen3.8 27B Dense benchmark evidence

This directory contains raw evidence produced by the Qwen3.8 benchmark profile. The legacy
MIMO evidence remains under `benchmark/evidence/` (not overwritten by this profile).

- `identity/environment.json` — model identity, host/versions, model artifact path/SHA.
- `backends/` — direct provider probes on the exact same GGUF blob:
  `ollama.json`, `enr.json`, `llamacpp.json`, `backend-comparison.json`.
- `domains/` — EVO-Code Domain A tools, Domain B sandbox, Domain C architecture,
  aggregated testing/autonomous/performance.
- `runs/` — one JSON per agent task run: workspace checksums, raw agent output/events,
  messages, token usage, independent hidden acceptance, Maven/mutation results.
- `config/` — controlled context-window and reasoning experiments.
- `optimization/` — isolated source patch, build log, focused regression tests,
  before/after measurement (production repository untouched).

No values in these files are synthesized. Missing/unavailable measurements are recorded
as null/absent and rendered as `N/A` or `NOT_TESTED` in reports.
