# Programming Results — EVO-Code vs OpenCode with Qwen3.8

Generated: 2026-12-27T20:46:43.294102+00:00

Primary comparison: exact same Qwen3.8 GGUF blob through Ollama `qwen3.8-bench-32k:latest`; EVO-Code isolated baseline product vs clean stock OpenCode config. Hidden acceptance tests are independent and never shown to agents.

## Task definitions

| Task | Complexity | Fixture | Repetitions planned |
|---|---|---|---|
| java-bugfix | small | Maven NumberUtils fix | 3 |
| java-feature | small | Maven TextUtils Javadoc implementation + tests | 1 |
| java-multimodule | medium | core+app Money formatting + tests | 1 |
| java-testgen | small (testing domain) | DiscountCalculator tests + mutation detection | 1 |

## Results

| Agent | Task | Run | Accepted | Hidden | Maven | API/RC state | Awaiting approval | Time (s) | Tools | Tests added | Mutants | Error |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| evo-code | java-bugfix | qwen38-evo-code-java-bugfix-r1 | PASS | PASS | PASS | WAITING_FOR_APPROVAL | PASS | 183.934 | 11 | N/A | N/A |  |
| evo-code | java-bugfix | qwen38-evo-code-java-bugfix-r2 | PASS | PASS | PASS | FAILED | FAIL | 146.448 | 12 | N/A | N/A |  |
| evo-code | java-bugfix | qwen38-evo-code-java-bugfix-r3 | PASS | PASS | PASS | WAITING_FOR_APPROVAL | PASS | 151.468 | 9 | N/A | N/A |  |
| evo-code | java-feature | qwen38-evo-code-java-feature-r1 | PASS | PASS | PASS | WAITING_FOR_APPROVAL | PASS | 169.685 | 8 | 9 | N/A |  |
| evo-code | java-multimodule | qwen38-evo-code-java-multimodule-r1 | PASS | PASS | PASS | WAITING_FOR_APPROVAL | PASS | 525.819 | 16 | 11 | N/A |  |
| evo-code | java-testgen | qwen38-evo-code-java-testgen-r1 | PASS | N/A | PASS | WAITING_FOR_APPROVAL | PASS | 371.367 | 8 | 24 | 3/3 |  |
| opencode | java-bugfix | qwen38-opencode-java-bugfix-r1 | PASS | PASS | PASS | 0 | FAIL | 459.08 | 12 | N/A | N/A |  |
| opencode | java-bugfix | qwen38-opencode-java-bugfix-r2 | PASS | PASS | PASS | 0 | FAIL | 279.194 | 10 | N/A | N/A |  |
| opencode | java-bugfix | qwen38-opencode-java-bugfix-r3 | PASS | PASS | PASS | 0 | FAIL | 242.37 | 11 | N/A | N/A |  |
| opencode | java-feature | qwen38-opencode-java-feature-r1 | PASS | PASS | PASS | 0 | FAIL | 305.068 | 8 | 9 | N/A |  |
| opencode | java-multimodule | qwen38-opencode-java-multimodule-r1 | PASS | PASS | PASS | 0 | FAIL | 724.119 | 14 | 10 | N/A |  |
| opencode | java-testgen | qwen38-opencode-java-testgen-r1 | PASS | N/A | PASS | 124 | FAIL | 900.065 | 10 | 7 | 3/3 |  |

## Per-task summary

| Agent | Task | Runs | Accepted | Acceptance rate | Mean time (s) | Mean tools | API states |
|---|---|---|---|---|---|---|---|
| evo-code | java-bugfix | 3 | 3 | 1 | 160.617 | 10.667 | FAILED, WAITING_FOR_APPROVAL |
| evo-code | java-feature | 1 | 1 | 1 | 169.685 | 8 | WAITING_FOR_APPROVAL |
| evo-code | java-multimodule | 1 | 1 | 1 | 525.819 | 16 | WAITING_FOR_APPROVAL |
| evo-code | java-testgen | 1 | 1 | 1 | 371.367 | 8 | WAITING_FOR_APPROVAL |
| opencode | java-bugfix | 3 | 3 | 1 | 326.881 | 11 | 0 |
| opencode | java-feature | 1 | 1 | 1 | 305.068 | 8 | 0 |
| opencode | java-multimodule | 1 | 1 | 1 | 724.119 | 14 | 0 |
| opencode | java-testgen | 1 | 1 | 1 | 900.065 | 10 | 124 |

## Acceptance and quality notes

- **EVO-Code programming correctness score:** 1; **OpenCode:** 1.
- Acceptance requires hidden acceptance tests + Maven tests pass; bugfix additionally requires visible test assertions unchanged; testgen requires production source unchanged and all applicable mutants detected.
- A task is not counted as successful merely because the agent produced code or reported completion.
- Minimality/quality metrics (files modified, lines) are preserved per run in `benchmark/evidence/qwen38/runs/`.

## Failure analysis

- **D-003 [high/TOOL_CALL_FORMAT_FAILURE] ENR native tool-call generation/continuation failed** — error={"error":"Model 'sha256-f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d' does not support tools (local ENR models are text-only)"} Cause: Backend rejected tool-calling capability or model output did not produce a valid tool call.
- **D-004 [medium/MODEL_FAILURE] ENR native structured JSON probe was invalid/incomplete** — content=```json
{
  "status": "ok",
  "count": 3
}
``` Cause: Response was not valid JSON matching requested schema.
- **D-005 [medium/MODEL_FAILURE] llama.cpp structured JSON probe was invalid/incomplete** — content=```json
{
  "status": "ok",
  "count": 3
}
``` Cause: Response was not valid JSON matching requested schema.
- **D-008 [medium/RECOVERY_FAILURE] opencode task timed out at harness level (qwen38-opencode-java-testgen-r1)** — returncode=124, timed_out=True, elapsed=900.065s, acceptance=True, tool events=10. Cause: The agent ran past the configured timeout before emitting a clean termination; workspace changes were nonetheless evaluated independently.
- **D-009 [high/RECOVERY_FAILURE] EVO-Code session ended FAILED although independent acceptance passed (qwen38-evo-code-java-bugfix-r2)** — state=FAILED, acceptance=True, hidden=True, maven=True; loop evidence='Repeated equivalent tool call detected (delegate_task called 3 times without progress). Change the arguments or approach, or provide a final answer; repeating the same call will terminate the task.' Cause: Model repeatedly invoked a tool (observed Qwen3.8 delegate_task with task 'final') instead of closing with a final answer; the loop guard terminated the run and the session was marked FAILED even though tests and hidden acceptance passed.

## Reproducibility

- Every run uses a fresh fixture copy (`benchmark/evidence/qwen38/runs/`), fresh isolated Git baseline, recorded baseline/initial tree SHA-256, raw agent output/events and independent evaluation in the same JSON.
- Fixture baseline checksums: `{"java-bugfix": "a57768fd7053cf5e7cac513b57524540186759fe24a3eb6dae548e2fd4572366", "java-feature": "dacafc078c02e00463a00b7c7c5915b1a840af04a3cf4167b6ffecdac10e891d", "java-multimodule": "f7b69c8d31c53ea935cf20d0f2507ed7311ed303d7c3133191eb5159a8b28563", "java-testgen": "5028b0307de718cb28236ac163f4d99457ab1cd6fdcecc2d75a45ba07d2ee60f", "tool-fixture": "bc0e0ea45594f3ecefdfb9e96cf2e22a77e973cb8417c9f36a963ab1d7b4c2d2"}`.
