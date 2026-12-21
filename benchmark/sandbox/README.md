# Sandbox Evaluation Fixture Notes

The live sandbox suite is implemented in `benchmark/evaluators/sandbox_evaluator.py`. It creates
two isolated fixture workspaces plus an outside-secret file and symlinks, registers both with an
isolated EVO-Code server, and measures:

- functional workspace isolation (same-named files in workspace A/B),
- `read_file`/`write_file`/`edit_file` path traversal and absolute-path rejection,
- symlink escape rejection,
- shell cwd traversal rejection,
- environment sanitization using injected canaries (`OPENAI_API_KEY`,
  `DEEPSEEK_API_KEY`, `BENCH_UNKNOWN_SECRET`),
- OS filesystem boundary behavior (shell reading an outside file) and network boundary behavior
  (shell connecting to localhost Ollama),
- timeout termination and lingering-process cleanup,
- execution performance (workspace creation, shell startup, file I/O, concurrent shell calls).

Baseline and optimized isolated servers are measured with the same fixture and canary
environment. Results are persisted under `benchmark/evidence/domains/` and summarized in
`reports/SANDBOX_EVALUATION.md` and `reports/raw-results.json`.
