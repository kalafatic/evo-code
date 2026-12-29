# EVO_CODE_PROVIDER_INTEGRATION_AUDIT_AND_REPAIR

**Date:** 2026-12-09
**Baseline:** Java 25 · Eclipse RCP / OSGi · Tycho

---

## 1. Executive summary

EVO-Code already had a provider-independent architecture (`LlmProvider` / `RuntimeRegistry` / `RuntimeAdapter`) with three concrete adapters — ENR native, Ollama and OpenAI-compatible (DeepSeek). The audit found the adapters functional but with four concrete defects around **reasoning responses, error classification, empty-response handling and retry** that made cloud reasoning models and transient provider errors look like "empty response".

Repairs were implemented without adding any new provider routing, tool engine or session infrastructure:

1. `ProviderException` now carries a machine-readable error **category** (auth / rate-limit / unavailable / timeout / context-length / invalid-model / invalid-request / stream-interrupted / empty / tool-call-invalid).
2. `HttpLlmSupport` classifies HTTP statuses and I/O failures and applies **bounded retry only to retryable** failures (429, 5xx, timeouts, stream interruption) — never 401.
3. `ChatResponse` now records **reasoning tokens** (without exposing chain-of-thought text) and an **incomplete** flag.
4. ENR, Ollama and OpenAI-compatible adapters now capture reasoning/thinking metadata and never treat a reasoning-only or prematurely-ended stream as a successful answer.
5. The agent loop retries an empty first pass once and reports a precise diagnostic instead of the misleading "context window too small".

All results verified by automated mock-based regression tests (340 tests, 0 failures) plus a real DeepSeek cloud smoke test.

---

## 2. Provider architecture (before repair)

- `eu.kalafatic.evocode.config.provider.LlmProvider` — provider SPI (`providerId`, `listModels`, `testConnection`, `complete`, config).
- `eu.kalafatic.evocode.config.runtime.RuntimeAdapter extends LlmProvider` — adds `id`, `type`, `endpoint`, `capabilities`, `stream`, `loadModel`/`unloadModel`/`pullModel`, `runtimeStatus`.
- `eu.kalafatic.evocode.config.runtime.RuntimeRegistry` — authoritative runtime registry (also implements `ProviderRegistry`).
- `eu.kalafatic.evocode.config.runtime.RuntimeAdapterFactory` — creates `EnrProvider`, `OllamaProvider`, `OpenAiCompatibleProvider` from registrations with vault-backed credential suppliers.
- `eu.kalafatic.evocode.config.provider.HttpLlmSupport` — shared JDK-HttpClient plumbing (JSON, SSE, NDJSON, bearer auth).
- `eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop` — native tool-calling agent loop (JSON tool protocol), consumes `ChatResponse.content`.

Execution path: Agent request → `SessionExecutor` → model selection (`resolveModel`) → `RuntimeRegistry.stream`/`complete` → adapter → `HttpLlmSupport` → provider API → parse → tool loop → evaluator.

**Defects found (before):**
- `HttpLlmSupport` threw `ProviderException("Provider returned HTTP 401: ...")` — no category, no retry, and a 401 could not be distinguished from any other failure.
- `OpenAiCompatibleProvider`/`OllamaProvider`/`EnrProvider` read only `content`; DeepSeek/ENR `reasoning_content`/`thinking` was discarded, so a reasoning-only pass became an empty answer.
- `ToolCallingAgentLoop` reported any empty completion as "context window too small" (misleading) with no retry.

---

## 3. Provider architecture (after repair)

Same architecture; the response model and error model were extended in place:

- `ProviderException.Category` (11 categories) + `isRetryable()`.
- `ChatResponse(content, finishReason, promptTokens, completionTokens, reasoningTokens, incomplete)` (backward-compatible 4-arg constructor kept).
- `HttpLlmSupport` retry wrapper (`MAX_RETRIES=2`, 300 ms backoff) over `sendOnce`/`openSseOnce`, plus `httpError`/`ioFailure` classification.
- Adapters capture reasoning deltas / usage `reasoning_tokens` and set `incomplete` on premature stream end.
- `ToolCallingAgentLoop` retries one empty completion and reports a precise diagnostic.

---

## 4. Relevant classes and methods

| Concern | Class / method |
|---|---|
| Error model | `ProviderException` (`category()`, `isRetryable()`) |
| Response model | `ChatResponse` (`reasoningTokens()`, `incomplete()`, `hasContent()`) |
| HTTP classify/retry | `HttpLlmSupport.sendOnce/openSseOnce`, `httpError`, `ioFailure`, `retry` |
| OpenAI-compatible | `OpenAiCompatibleProvider.complete/stream`, `reasoningTokens`, `hasNonBlank` |
| Ollama | `OllamaProvider.complete/stream`, `reasoningChunks` |
| ENR native | `EnrProvider.parseChatResponse/stream`, `reasoningCount` |
| Agent loop | `ToolCallingAgentLoop.run` (empty-pass retry) |

---

## 5. Root causes

1. **No error taxonomy** — all HTTP/IO failures collapsed into one exception type/message; a `401 Authentication Fails (governor)` was indistinguishable from a 500 or timeout.
2. **No retry** — transient 429/5xx/timeouts were terminal.
3. **Reasoning ignored** — `content` was the only field read; DeepSeek's `reasoning_content`/usage `reasoning_tokens` and ENR/Ollama `thinking` were dropped, so reasoning models appeared to return empty.
4. **Empty response misdiagnosed** — the loop's "context window too small" message was a guess, not a fact.

---

## 6. Implemented fixes

- `ProviderException` category enum + constructors + `isRetryable()`.
- `ChatResponse` extended (reasoning tokens + incomplete), backward compatible.
- `HttpLlmSupport` status/IO classification and bounded retry (429/5xx/timeout/stream-interrupted only).
- Reasoning capture in ENR/Ollama/OpenAI-compatible adapters (streaming + blocking).
- `ToolCallingAgentLoop` single empty-pass retry + accurate diagnostic.

---

## 7. Capability status

| Capability | ENR Native | Ollama | DeepSeek (OpenAI-compatible) |
|---|---|---|---|
| Registration/selection | PASS (type `enr`) | PASS (type `ollama`) | PASS (type `openai`) |
| Model discovery | PASS (`/enr/v1/models`) | PASS (`/api/tags` + `/api/ps`) | PASS (`/models`) |
| Model ID resolution | PASS | PASS | PASS |
| Inference | PARTIAL (runtime returns empty content for its loaded models — ENR-side) | PASS (mock + live) | PASS (live smoke) |
| Streaming | PASS (mock) | PASS (mock + live) | PASS (mock + live) |
| Tool calling | PASS (shared harness) | PASS (shared harness) | PASS (shared harness) |
| Reasoning handling | PASS (captured, not exposed) | PASS | PASS |
| Error classification | PASS | PASS | PASS |
| Retry/recovery | PASS | PASS | PASS (429/5xx retried; 401 not) |

Other capabilities: provider identity/fallback observable (runtime id recorded on session + SSE `runtimeId`/`model`), streaming cancellation, token usage reporting.

---

## 8. Build results

- `mvn -B clean verify` (Java 25, Tycho): **BUILD SUCCESS**.
- **Tests run: 340, Failures: 0, Errors: 0, Skipped: 2** (skips: opt-in live DeepSeek + opt-in live Ollama).

---

## 9. Regression test results (automated, deterministic mocks)

New tests:
- `ProviderErrorClassificationTest` — 401→AUTHENTICATION_FAILED (no retry), 429→RATE_LIMITED (retried), 500→PROVIDER_UNAVAILABLE (retried), 404→INVALID_MODEL, 400 context-length→CONTEXT_LENGTH_EXCEEDED, `isRetryable()`.
- `ReasoningResponseTest` — OpenAI reasoning tokens from usage, incomplete detection, streaming reasoning-then-content, Ollama `thinking` captured but not exposed.
- `ProviderToolCallingTest` — deterministic `CalculatorTool`: model requests tool → parsed → executed → result returned to model → final answer; empty first pass retried once and recovers.

Existing suites (ENR/Ollama/OpenAI providers, streaming, agent-loop response handling) all green.

---

## 10. Real-provider smoke test results

- **DeepSeek** (`deepseek-v4-pro`, `https://api.deepseek.com`): PASS — `latencyMs=1331`, `promptTokens=90`, `completionTokens=31`, `reasoningTokens=29`, `finishReason=stop`.
- **Ollama** (local `127.0.0.1:11434`): reachable (`version 0.40.16`), `evo:latest` streamed tokens → `done`.
- **ENR** (local `127.0.0.1:28780`): reachable (`/enr/v1/health` UP, 2 devices); model discovery and adapter integration work, but the ENR runtime itself returns **empty content** for its loaded models (`eval_count:0`). This is an **ENR-side runtime limitation**, not an EVO-Code adapter defect — documented below, not silently "fixed" in EVO-Code.

---

## 11. Remaining limitations

1. **ENR runtime returns empty generations** for its currently loaded models (ENR-side). EVO-Code correctly reports this as a `RESPONSE_EMPTY` error rather than false success.
2. **Native provider `tool_calls`** are not consumed; EVO-Code uses its own JSON tool protocol inside `content` (provider-independent and shared by all adapters). This is by design, not a defect.
3. The OpenAI-compatible streaming usage block is only read when the provider returns it; otherwise reasoning is counted as chunk count (documented in `ChatResponse`).
4. The live DeepSeek smoke test is opt-in (`-Devo-code.live.deepseek=true`) to keep the default suite deterministic.

---

## 12. Files changed

- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/ProviderException.java`
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/ChatResponse.java`
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/HttpLlmSupport.java`
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/OpenAiCompatibleProvider.java`
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/OllamaProvider.java`
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/EnrProvider.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/orchestration/ToolCallingAgentLoop.java`
- `tests/.../config/ProviderErrorClassificationTest.java` (new)
- `tests/.../config/ReasoningResponseTest.java` (new)
- `tests/.../config/DeepSeekLiveSmokeTest.java` (new)
- `tests/.../harness/ProviderToolCallingTest.java` (new)
- `tests/eu.kalafatic.evocode.tests/pom.xml` (live-deepseek flag)

No commits or pushes. No credentials exposed.

---

## 13. Recommended next steps

1. **ENR-side:** investigate why loaded ENR models emit `completion_tokens: 0` (empty content) — required ENR change, outside EVO-Code.
2. Optionally consume provider-native `tool_calls` as a fallback when the JSON-in-content protocol is not followed.
3. Add a per-provider `X-request-id`/latency capture into the audit event for observability.
