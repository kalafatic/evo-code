# Phase-2 Remaining Defects and Limitations

- **Baseline EVO-Code / high** — Programming task not accepted: java-feature (p2-baseline-evo-code-java-feature-r1): acceptance=false; api=FAILED; protocol_error=True; error=
- **Baseline EVO-Code / high** — Programming task not accepted: java-feature (p2-baseline-evo-code-java-feature-r2): acceptance=false; api=FAILED; protocol_error=True; error=
- **Baseline EVO-Code / high** — Programming task not accepted: java-feature (p2-baseline-evo-code-java-feature-r3): acceptance=false; api=FAILED; protocol_error=True; error=
- **Baseline EVO-Code / high** — Programming task not accepted: java-multimodule (p2-baseline-evo-code-java-multimodule-r1): acceptance=false; api=FAILED; protocol_error=True; error=
- **Baseline EVO-Code / high** — Programming task not accepted: java-multimodule (p2-baseline-evo-code-java-multimodule-r2): acceptance=false; api=FAILED; protocol_error=False; error=
- **Baseline EVO-Code / high** — Programming task not accepted: java-multimodule (p2-baseline-evo-code-java-multimodule-r3): acceptance=false; api=FAILED; protocol_error=False; error=
- **Baseline EVO-Code / high** — Programming task not accepted: java-testgen (p2-baseline-evo-code-java-testgen-r1): acceptance=false; api=FAILED; protocol_error=True; error=
- **Baseline EVO-Code / high** — Programming task not accepted: java-testgen (p2-baseline-evo-code-java-testgen-r2): acceptance=false; api=FAILED; protocol_error=True; error=
- **Baseline EVO-Code / high** — Programming task not accepted: java-testgen (p2-baseline-evo-code-java-testgen-r3): acceptance=false; api=FAILED; protocol_error=True; error=
- **OpenCode reference / low** — Reference task not accepted: java-multimodule (p2-opencode-java-multimodule-r2): acceptance=false; rc=124; elapsed=360.033s; error=
- **OpenCode reference / low** — Reference task not accepted: java-multimodule (p2-opencode-java-multimodule-r3): acceptance=false; rc=1; elapsed=167.159s; error={'type': 'compaction.failed', 'message': 'Compaction summary reached the output token limit'}
- **OpenCode reference / low** — Reference task not accepted: java-testgen (p2-opencode-java-testgen-r3): acceptance=false; rc=124; elapsed=360.017s; error={'type': 'provider.invalid-output', 'message': 'OpenAI Chat stream ended without finish_reason', 'status': 200}
- **Optimized EVO-Code / medium** — Change-producing sessions still stop at WAITING_FOR_APPROVAL: 12 optimized EVO-Code sessions await human approval; API COMPLETED requires explicit review approval (OPT-09 not implemented).
- **Environment / ENR / medium** — Production ENR service process remains stale: Fresh isolated ENR runtime using current jars completed MIMO via EVO-Code EnrProvider; production 28780 process started before current jar build and was not restarted (external runtime action required).
- **OS sandbox / low** — Landlock sandbox scope and portability boundaries: Linux Landlock ABI>=4 required; read-only system paths and Maven repository are allowed for builds; TCP bind/connect denied (Landlock network rights; UDP not restricted by Landlock). Helper JVM adds shell-startup overhead measured below.
- **Evaluator / low** — Independent LLM evaluator can still return non-JSON output: EvaluationEngine remains strict-verdict JSON; malformed evaluator output yields INCONCLUSIVE and falls back to deterministic verification.
- **Reference systems / low** — No best-available competitor comparison: Aider not benchmarked; Claude Code and Codex CLIs unavailable; OpenCode architecture/sandbox not independently audited.

## Deferred roadmap items

- OPT-09: configurable verified auto-approval for change sets (human approval gate remains).
- UDP network egress restriction is not covered by Landlock network rights; TCP bind/connect is blocked.
- MCP integration remains absent from EVO-Code live tool catalog (not in Phase-2 P0/P1 scope).
- Aider/Claude Code/Codex reference comparison remains unavailable/not benchmarked.
