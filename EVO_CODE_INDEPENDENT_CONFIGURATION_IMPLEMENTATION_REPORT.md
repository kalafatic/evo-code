# EVO-Code Independent Configuration Implementation Report

**Date:** 2026-12-21  
**Repository:** `/home/petr/git/evo-code-221126`  
**Implementation status:** IMPLEMENTED (configuration backend, REST API, shared client, Web UI, RCP view, tests); full Maven/Tycho `verify` passed; configuration-level negotiation verified with a live ENR validation server. Token-level model inference was not executed for the reasons in Limitations.

---

## 1. Executive Summary

EVO-Code now owns an independent engineering-harness configuration subsystem. It is persisted separately from ENR at:

```text
<dataDir>/evo-code/config/evo-code-config.json
<dataDir>/evo-code/config/backups/evo-code-config-*.json
```

`<dataDir>` is the EVO-Code data directory (default `~/.evo-code`; override with `-Devo.code.config.dir`). EVO-Code never reads or writes the ENR configuration file and contains no ENR inference-runtime sections (`runtime`, `security`).

A single service (`EvoCodeConfigurationService`) is the authority. It is registered as an OSGi service by `ConfigActivator`, routed through the existing `EvoCodeApi` server at `/api/v1/config*`, consumed by the existing shared `EvoCodeApiClient`, and rendered by both:

- EVO-Code Web Configuration UI (`/config.html`)
- EVO-Code native SWT/JFace RCP Configuration UI (`EvoCodeConfigurationView`, registered as `eu.kalafatic.evocode.ui.views.configuration`)

Both surfaces have the required ten tabs: **Overview, Providers, Models, Agents, Context, Permissions, Orchestration, Profiles, Diagnostics, Configuration**.

ENR and EVO-Code negotiate runtime capability explicitly over HTTP (`POST <ENR>/api/v1/config/negotiate`). ENR owns inference allocation/effective context; EVO-Code owns harness suitability, agent policy, tools, orchestration, permissions and profiles. Conflicts identify the responsible owner and required correction; neither system silently overrides the other.

---

## 2. Ownership and Independence

| Concern | EVO-Code-owned setting | ENR-owned setting |
|---|---|---|
| Configuration owner | `EVO-CODE` | `ENR` |
| File | `<dataDir>/evo-code/config/evo-code-config.json` | `<dataDir>/config/enr-config.json` |
| Default data root | `~/.evo-code` (or `evo.code.config.dir`) | `~/.enr/env` (or `enr.config.dir`) |
| Harness sections | `providers`, `models`, `agents`, `context`, `generation`, `tools`, `orchestration`, `permissions`, `profiles` | `runtime`, `context`, `generation`, `reasoning`, `tools`, `security`, `models`, `providers`, `permissions`, `profiles` |
| What it decides | Provider endpoint and credentials reference, model aliases/routes, agent roles/models/context/output/permissions/prompts, harness context budgeting/compaction/overflow, tool definitions and loop detection, orchestration/delegation/retries, EVO-Code permissions, workload profiles | Inference runtime/GPU allocation/context allocation/effective context/reasoning defaults/native tool protocol/model profiles and load state |
| Cross-file reads/writes | None | None |

The service validates `owner == "EVO-CODE"`, schema version, required sections, active profile existence, provider endpoints, model alias/provider mappings, route context bounds, built-in agent roles, read-only role safety, orchestration bounds, permission restrictions, profiles and tool definitions.

Live independence evidence (`config-validation-evidence/evidence/cross_surface_persistence.json` in `/home/petr/git/enr-221126`):

- `sameFile=false`
- ENR top-level sections and EVO-Code top-level sections are disjoint in ownership (`enrHasAgentsOrOrchestration=false`, `evoHasRuntimeOrSecurity=false`).

---

## 3. Configuration Schema, Defaults and Profiles

### 3.1 Schema

- `owner`: `"EVO-CODE"`
- `schemaVersion`: `1`
- `revision`: monotonically incremented on successful save/reset/import/rollback
- `activeProfile`: active workload profile (`DEFAULT` by default)

### 3.2 Default sections

| Section | Defaults (summary) |
|---|---|
| `providers` | `enr` (`type=enr`, endpoint default `http://127.0.0.1:28780`, protocol `enr_rest`, auth reference only, connect timeout 5000 ms, request timeout 300000 ms, streaming/toolCallSupport true, retry maxAttempts 2 / backoff 500 ms, parameter mapping), `ollama` (`http://127.0.0.1:11434`), `openai-compatible` |
| `models` | `defaultModelAlias=mimo-oracle`, aliases including `mimo-oracle`, `nemotron`, `qwen3-coder`, routes with required context/output reservation/required capabilities, model-to-provider mapping |
| `context` | `maxHarnessContextTokens=32768`, `inputBudgetTokens=24576`, `outputReservationTokens=4096`, `toolSchemaReservationTokens=2048`, `systemPromptReservationTokens=2048`, `safetyMarginTokens=1024`, `compactionEnabled=true`, `compactionThresholdPercent=80`, `overflowBehavior=negotiate_then_reduce_or_report_conflict`, `verifyRuntimeContext=true` |
| `generation` | `outputTokenBudget=4096`, `temperature=0.2`, `topP=0.9`, `topK=40`, `repetitionPenalty=1.05`, `stopSequences=[]`, `reasoning={enabled=true, defaultLevel=medium, supportedLevels=[off, low, medium, high], tokenBudget=2048}`, `providerSpecific={}` |
| `tools` | `schemaVersion=1`, `parseMode=native_then_json`, `continuationEnabled=true`, `errorRecovery=retry_once_then_report`, `timeoutSeconds=120`, `cancellation=true`, loop detection enabled with `maxRepeats=3`/`windowSize=8`, definitions for `read_file`, `write_file`, `edit_file`, `list_files`, `search`, `shell`, `build`, `test`, `git_status`, `git_diff`, `delegate_task` |
| `agents` | `ARCHITECT` (mimo-oracle, 32768, 4096, read-only, read-only workspace isolation, reasoning high/2048), `BUILD` (mimo-oracle, read/write, shell + build + test + delegate, optional isolation, reasoning medium/2048), `TESTER` (mimo-oracle, read-only with shell/build/test, OS isolation required), `REVIEWER` (nemotron, read-only, reasoning high/2048, no shell, OS isolation required) |
| `permissions` | `readWorkspace=true`, `writeWorkspace=true`, `shellExecution=false`, `processExecution=false`, `buildExecution=true`, `testExecution=true`, `agentDelegation=true`, `filesystemAccess=workspace_only`, `workspaceRestrictions=[<user.home>/git]`, `destructiveOperationProtection=true`, `readOnlyAgentsRequireOsIsolation=true`, `shellRequiresWorkspaceSandbox=true` |
| `orchestration` | `delegationEnabled=true`, `maxDelegationDepth=2`, `childAgentTimeoutSeconds=600`, `parentChildCommunication=structured_result`, `failurePropagation=fail_parent_on_required_child`, `resultAggregation=merge_with_conflicts`, `independentVerification=true`, `cancellation=propagate`, `retries={maxAttempts=2, backoffMs=500}` |
| `profiles` | `DEFAULT`, `ARCHITECTURE`, `PROGRAMMING`, `TESTING`, `CODE_REVIEW`, `LONG_RUNNING_AGENT`, `MODEL_SPECIFIC` |

### 3.3 Built-in profiles

| Profile | Overrides |
|---|---|
| `DEFAULT` | Production default for professional software engineering, architecture, programming, debugging, testing and agent orchestration |
| `ARCHITECTURE` | `context.outputReservationTokens=4096`; `orchestration.maxDelegationDepth=2`; `agents.ARCHITECT.reasoning.level=high` |
| `PROGRAMMING` | `generation.outputTokenBudget=4096`; `orchestration.retries.maxAttempts=3` |
| `TESTING` | `context.inputBudgetTokens=16384`; `permissions.buildExecution=true`, `testExecution=true` |
| `CODE_REVIEW` | `agents.REVIEWER.reasoning.level=high` |
| `LONG_RUNNING_AGENT` | `orchestration.childAgentTimeoutSeconds=1800`, `maxDelegationDepth=3`; `tools.timeoutSeconds=600` |
| `MODEL_SPECIFIC` | Per-model routing remains authoritative |

### 3.4 Validation and safety rules

- `ARCHITECT`, `TESTER`, `REVIEWER` must not have source write permission by default and must require OS-level workspace isolation.
- Context values must be positive and within supported bounds; output reservation and harness budgets are validated.
- Provider endpoints must be non-blank; model aliases, providers and route mappings must exist.
- `config.owner` must be `EVO-CODE`; missing sections, invalid temperature/topP, invalid overflow behavior and invalid retry/timeout values are rejected with owner-tagged issues.
- Invalid saves return HTTP 422 with `saved=false`, leave the current revision untouched, and do not overwrite the persisted file.
- Successful saves apply best-effort core `CoreConfiguration` sync (provider, endpoint, default model) while keeping the independent EVO-Code file authoritative for harness policy.
- Lifecycle response distinguishes immediate changes, provider/endpoint reconnect/restart requirements (`requiresServiceRestart`), and agent/orchestration changes that apply to new sessions (`requiresAgentReload`). EVO-Code never restarts services automatically.

---

## 4. Backend, API and Shared Client

### 4.1 Implementation files

| File | Purpose |
|---|---|
| `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/system/EvoCodeConfigurationService.java` | Single EVO-Code configuration authority: defaults, validation, atomic persistence, backups, rollback, reset, import/export, effective configuration, diagnostics, negotiation with ENR |
| `plugins/eu.kalafatic.evocode.config/META-INF/MANIFEST.MF` | Exports `eu.kalafatic.evocode.config.system` |
| `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/internal/ConfigActivator.java` | Constructs and registers `EvoCodeConfigurationService` as an OSGi service |
| `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeApi.java` | Routes `/api/v1/config*`; maps revision conflicts to HTTP 409 `CONFLICT`; string-JSON facade keeps config JSON OSGi-safe across bundles |
| `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/internal/ServerActivator.java` | Injects configuration service supplier into `EvoCodeApi` |
| `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeHttpServer.java` | Reads PUT request bodies from NanoHTTPD's temporary `content` file as well as POST `postData` |
| `plugins/eu.kalafatic.evocode.client/src/eu/kalafatic/evocode/client/EvoCodeApiClient.java` | Shared configuration client methods for Web/RCP/CLI |
| `plugins/eu.kalafatic.evocode.server/web/config.html`, `web/css/config.css`, `web/js/config.js` | Web Configuration UI |
| `plugins/eu.kalafatic.evocode.server/web/index.html`, `web/settings.html` | Navigation links to `config.html` |
| `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/views/EvoCodeConfigurationPanel.java` | Native SWT/JFace ten-tab configuration panel shared by RCP view and standalone screenshot harness |
| `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/views/EvoCodeConfigurationView.java` | Eclipse `ViewPart` wrapper using `RuntimeConnection.instance().api()` |
| `plugins/eu.kalafatic.evocode.ui/plugin.xml` | Registers view `eu.kalafatic.evocode.ui.views.configuration` |
| `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/EvoCodePerspectiveFactory.java` | Adds configuration view shortcut to perspective |

### 4.2 REST endpoints

| Method | Path | Behavior |
|---|---|---|
| GET | `/api/v1/config` | Full snapshot (configuration, effective, validation, diagnostics, defaults, file locations) |
| PUT/POST | `/api/v1/config` | Save configuration with `expectedRevision`; returns HTTP 409 `CONFLICT` on revision conflict, HTTP 422 with validation on invalid config |
| POST | `/api/v1/config/validate` | Validate proposed configuration without saving |
| POST/PUT | `/api/v1/config/save` | Save configuration with revision check |
| POST/PUT | `/api/v1/config/reset` | Back up current file and restore built-in defaults |
| GET | `/api/v1/config/export` | Export with `exportMetadata` |
| POST | `/api/v1/config/import` | Validate and atomically import with revision check |
| GET | `/api/v1/config/backups` | List backups and backup directory |
| POST | `/api/v1/config/rollback` | Back up current file and restore selected backup |
| GET | `/api/v1/config/diagnostics` | Diagnostics plus validation |
| GET | `/api/v1/config/effective` | Effective configuration after active-profile overlay plus diagnostics |
| POST/GET | `/api/v1/config/negotiate` | Calls ENR negotiation contract and adjudicates harness suitability |

Shared `EvoCodeApiClient` methods: `configurationSnapshot`, `validateConfiguration`, `saveConfiguration`, `resetConfiguration`, `exportConfiguration`, `importConfiguration`, `configurationBackups`, `rollbackConfiguration`, `configurationDiagnostics`, `negotiateConfiguration`.

### 4.3 Runtime negotiation

EVO-Code sends the harness requirement to ENR:

```json
{
  "model": "mimo-oracle",
  "requiredContext": 32768,
  "reservedOutput": 4096,
  "requiredCapabilities": ["chat", "streaming", "tool_calling", "reasoning"]
}
```

The EVO-Code response includes `owner=EVO-CODE`, `requestedAlias`, `requestedEnrModel`, `provider`, `enrEndpoint`, `requiredContext`, `reservedOutput`, `enr` (the full ENR answer), aggregated `conflicts`, `effectiveContext`, `availableInputContext`, `capabilities`, and on success `harnessEffectiveInputContext = min(harness inputBudgetTokens, ENR availableInputContext)`.

Behavior:

- ENR owns allocation; EVO-Code never claims ENR's reduced context as satisfying the harness requirement.
- If ENR is `CONFLICT` or effective context is below `requiredContext`, EVO-Code returns `CONFLICT` and includes an ENR-owned conflict instructing to change ENR configuration or reduce EVO-Code `requiredContext`.
- If ENR is unreachable, EVO-Code returns `UNREACHABLE` with an EVO-Code-owned `enr.endpoint` conflict.
- Default ENR endpoint resolution uses `-Devo-code.enr.endpoint` when set, then runtime registry, then configured `providers.enr.endpoint`, then `EnrProvider.DEFAULT_BASE_URL`.

---

## 5. Presentation Surfaces

### 5.1 Web Configuration UI

Files: `plugins/eu.kalafatic.evocode.server/web/config.html`, `web/css/config.css`, `web/js/config.js`.

Required tabs (all present): **Overview, Providers, Models, Agents, Context, Permissions, Orchestration, Profiles, Diagnostics, Configuration**.

Capabilities:

- Professional light Eclipse-style rectangular UI; no rounded-card/childish styling.
- Structured forms for providers, model aliases/routes, agents (role/model/context/output/timeout/system prompt/reasoning/permissions), context budgets, permissions, orchestration/retries, profiles, tools, diagnostics and configuration persistence.
- Save & Apply, Validate, Reload, Restore Defaults, Export, Import, rollback, provider/negotiation preview, diagnostics refresh.
- HTTP 409 revision conflict displays a conflict banner and does not overwrite the current revision.
- Uses only `/api/v1/config*`; no duplicated configuration logic in the browser.

Screenshots (actual captured from the running validation server):

- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_web/evocode-web-config.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_web/evocode-web-context.png`

Relative paths from this repository: `../enr-221126/config-validation-evidence/screenshots/evocode_web/...`

![EVO-Code Web Configuration](../enr-221126/config-validation-evidence/screenshots/evocode_web/evocode-web-config.png)

![EVO-Code Web Context](../enr-221126/config-validation-evidence/screenshots/evocode_web/evocode-web-context.png)

### 5.2 RCP Configuration View (native SWT/JFace)

Files:

- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/views/EvoCodeConfigurationView.java` — Eclipse `ViewPart`, obtains the shared `EvoCodeApiClient` through `RuntimeConnection.instance().api()`.
- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/views/EvoCodeConfigurationPanel.java` — native SWT/JFace ten-tab panel; shared by the view and the standalone screenshot harness.
- Registered in `plugins/eu.kalafatic.evocode.ui/plugin.xml` as view `eu.kalafatic.evocode.ui.views.configuration` and added to the perspective view shortcut list.

The RCP view calls the same `EvoCodeApiClient` and backend configuration service as the Web UI; no configuration logic is implemented in the view. It includes validation, save/apply, reload, restore defaults, export/import, rollback, diagnostics refresh, provider/agent/orchestration forms and negotiation preview.

Screenshots (ten tabs):

- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-01-overview.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-02-providers.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-03-models.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-04-agents.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-05-context.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-06-permissions.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-07-orchestration.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-08-profiles.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-09-diagnostics.png`
- `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-10-configuration.png`

Relative paths from this repository: `../enr-221126/config-validation-evidence/screenshots/evocode_rcp/...`

![EVO-Code RCP Configuration overview](../enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-01-overview.png)

![EVO-Code RCP Agents](../enr-221126/config-validation-evidence/screenshots/evocode_rcp/evocode-rcp-04-agents.png)

### 5.3 Cross-interface persistence and conflict handling

Live verification against the isolated EVO-Code validation server (`127.0.0.1:29790`):

| Step | Observed result |
|---|---|
| Initial state | `revision=1`, `activeProfile=DEFAULT` |
| Save `ARCHITECTURE` via `/api/v1/config/save` | HTTP 200, `saved=true`, `revision=2` |
| Read persisted file `evo-code-config.json` | `revision=2`, `activeProfile=ARCHITECTURE` |
| GET `/api/v1/config` (same endpoint used by Web/RCP) | `revision=2`, `activeProfile=ARCHITECTURE` |
| Save with stale revision 1 | HTTP 409 `{"code":"CONFLICT","message":"Configuration revision conflict: expected 1 but current revision is 2 (owned by EVO-CODE; reload and merge before saving)",...}` |
| State after rejected stale save | Still `revision=2`, `activeProfile=ARCHITECTURE` |
| Rollback to pre-save backup | HTTP 200, `rolledBack=true`, `revision=3`, `activeProfile=DEFAULT` |
| Second save (`PROGRAMMING`, rev 4) and RCP shared-client refresh | Persisted file, GET API and `EvoCodeApiClient` probe all report `revision=4`, `activeProfile=PROGRAMMING` |
| Rollback to pre-save snapshot | HTTP 200, `rolledBack=true`, `revision=5`, `activeProfile=DEFAULT` |

Evidence: `/home/petr/git/enr-221126/config-validation-evidence/evidence/cross_surface_persistence.json`.

---

## 6. Build Results

| Command | Result |
|---|---|
| `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -q -DskipTests package` | **SUCCESS** (exit 0) |
| `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o verify` (full reactor + Tycho tests) | **BUILD SUCCESS**. Tests: 401 run, 0 failures, 0 errors, 4 skipped (live-model/Ollama/DeepSeek live tests skipped by default configuration). |

Note: system `mvn` 3.8.7 + Tycho 5 fails in this environment; the project wrapper `./mvnw` with Java 25 is used as established for this repository.

The build updated generated files under `plugins/*/target/` and the product output (for example `plugins/eu.kalafatic.evocode.ui/target/*`, `plugins/eu.kalafatic.evocode.ui.inference/target/*`, `plugins/org.slf4j.nop/target/*`). These are build artifacts, not source changes; they were preserved.

---

## 7. Test Results

### 7.1 Configuration test class

`tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/config/EvoCodeConfigurationServiceTest.java` — **6 tests, 0 failures, 0 errors**:

1. `builtInDefaultsOwnershipAndValidation` — ownership, schema version, sections, built-in profiles, built-in agent roles, read-only roles have `write=false` and `osWorkspaceIsolation=required`, validation valid, no ENR sections `runtime`/`security`.
2. `persistenceRevisionRollbackResetAndProfiles` — revision increment, restart persistence from disk, stale revision rejection, backup + rollback, custom profile effective override, export, reset defaults, import.
3. `validationRejectsUnsafeReadOnlyAgentAndBadReservations` — rejects read-only agent write permission, invalid context input budget, blank provider endpoint; invalid save leaves revision untouched.
4. `negotiationWithActualHttpRuntimeContract` — real HTTP interaction with an ENR-compatible HTTP endpoint (not a Java mock of the service): MiMo 32768 → `READY`, effective 32768, available input 28672, harness effective input 24576; MiMo 65536 → `CONFLICT`, conflict owned by ENR.
5. `realHttpConfigApiAndSharedClientLifecycle` — starts real `EvoCodeApi` + `EvoCodeHttpServer` on a real port, uses shared `EvoCodeApiClient` over real HTTP: snapshot, save, validate, negotiation, export, backups, rollback, PUT body transport, HTTP 409 stale revision conflict.
6. `webConfigurationAssetsDeliveredWithRequiredTabs` — verifies all ten required tab labels and configuration JS/CSS assets are delivered from the server bundle, plus `settings.html` link.

### 7.2 Full test run

`JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o verify`:

- **Total: 401 tests, 0 failures, 0 errors, 4 skipped**
- Skipped tests are pre-existing live tests (`RealModelEndToEndTest`, one `EnrLiveIntegrationTest` case, `DeepSeekLiveSmokeTest`, `LiveOllamaTest`) that require configured live models/endpoints and are skipped by default.
- All OSGi wiring, client, cross-client, server, config, harness, persistence, Java tooling, RCP smoke and product build modules succeeded.

### 7.3 Live cross-system validation used by this report

The isolated EVO-Code headless server (`product/.../evo-code-headless`) was started on `127.0.0.1:29790` with:

```text
-vm /usr/lib/jvm/java-25-openjdk-amd64/bin/java
-data /tmp/opencode/evocode_config_validation/workspace
-Devo-code.home=/tmp/opencode/evocode_config_validation
-Devo-code.enr.endpoint=http://127.0.0.1:29781
```

The real ENR validation server on `127.0.0.1:29781` (isolated from production ENR on `28780`, PID `3242766` untouched) provided the negotiation endpoint. EVO-Code negotiation results:

| Scenario | EVO-Code status | ENR status | Effective | Available input | Harness input | Notes |
|---|---|---|---:|---:|---:|---|
| MiMo 32768 / reserve 4096 / chat,streaming,tool_calling,reasoning | READY | READY | 32768 | 28672 | 24576 | Conflict-free |
| MiMo 200000 | CONFLICT | CONFLICT | 65536 | 61440 | — | ENR conflict propagated with owner ENR |
| Nemotron 32768 | READY | READY | 32768 | 28672 | 24576 | ENR reasoning high/3072, tools `openai_tools` |
| Qwen3-Coder 32768 | READY | READY | 32768 | 28672 | 24576 | Max context 131072 |
| Qwen3-Coder 131072 default | CONFLICT | CONFLICT | 65536 | 61440 | — | ENR runtime bound |
| Qwen3-Coder 131072 with ENR runtimeMax 131072 | READY | READY | 131072 | 126976 | 24576 | ENR saved/rolled back around test |
| Llama 32768 | READY | READY | 32768 | 28672 | 24576 | Another architecture family (`llama3`) |

Evidence: `/home/petr/git/enr-221126/config-validation-evidence/evidence/negotiation_matrix.json` and `installed_models_evidence.json`.

---

## 8. Files and Components Modified

### New EVO-Code files

- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/system/EvoCodeConfigurationService.java`
- `plugins/eu.kalafatic.evocode.server/web/config.html`
- `plugins/eu.kalafatic.evocode.server/web/css/config.css`
- `plugins/eu.kalafatic.evocode.server/web/js/config.js`
- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/views/EvoCodeConfigurationPanel.java`
- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/views/EvoCodeConfigurationView.java`
- `tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/config/EvoCodeConfigurationServiceTest.java`

### Modified EVO-Code source/config files

- `plugins/eu.kalafatic.evocode.client/src/eu/kalafatic/evocode/client/EvoCodeApiClient.java` — configuration client methods.
- `plugins/eu.kalafatic.evocode.config/META-INF/MANIFEST.MF` — exports `eu.kalafatic.evocode.config.system`.
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/internal/ConfigActivator.java` — registers `EvoCodeConfigurationService`.
- `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeApi.java` — `/api/v1/config*` routing, string-JSON facade, 409 conflict mapping.
- `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeHttpServer.java` — PUT body reading support.
- `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/internal/ServerActivator.java` — injects configuration service supplier.
- `plugins/eu.kalafatic.evocode.server/web/index.html` — Configuration navigation link.
- `plugins/eu.kalafatic.evocode.server/web/settings.html` — Configuration link.
- `plugins/eu.kalafatic.evocode.ui/plugin.xml` — registers configuration view.
- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/EvoCodePerspectiveFactory.java` — adds configuration view shortcut.

No destructive Git operations were performed; no commit/push/reset/checkout/clean was run.

---

## 9. Limitations and Unverified Items

1. **Real token-level model inference was not executed against MiMo, Nemotron or Qwen3-Coder.** Configuration negotiation, persistence, cross-surface refresh/conflicts, agent/orchestration settings and installed-model metadata were verified with real HTTP servers. The production ENR service was not restarted, and the GPU was occupied by an external Ollama runner (~14 GiB of 16 GiB VRAM); loading large models into an isolated EVO-Code/ENR pair to generate tokens was avoided to prevent disturbing shared runtime state.
2. **Installed model evidence:** Ollama `/api/show` confirms actual installed `qwen3-coder-30b-32k/128k` (`qwen3moe`, 30.5B Q4_K_M, context 262144, completion/tools), `nemotron-3.5-lightning` (`nemotron_h_moe`, 32.9B, context 1048576, completion/tools/thinking) and `mimo-oracle` (`qwen35`, 9.0B Q8_0, context 262144, tools/thinking/completion). Production ENR reports MiMo loaded and ready with `architecture=qwen35`, `max_seq_len=262144`, currently on CPU. Qwen3-Coder has no local GGUF under ENR model directories; ENR negotiation therefore validated the configured profile rather than an ENR-loaded Qwen3-Coder instance.
3. **Live tests skipped by default:** `RealModelEndToEndTest`, `EnrLiveIntegrationTest` (one case), `DeepSeekLiveSmokeTest`, `LiveOllamaTest` remain skipped in the full `verify` run because live model properties are not enabled by default. The new `EvoCodeConfigurationServiceTest` uses real HTTP servers and a real ENR-compatible contract endpoint, not mocked Java services, and additionally the manual validation used the real isolated ENR server.
4. **RCP screenshot capture** uses the standalone SWT shell harness for automated PNGs because the Tycho build produces the headless server product and there is no interactive Eclipse workbench product launched in this environment. The registered Eclipse `ViewPart` is compiled and covered by `RcpWorkbenchSmokeTest`/bundle resolution tests; the same `EvoCodeConfigurationPanel` renders both the view and the harness.
5. **Web screenshot capture** uses SWT Browser on `DISPLAY=:1` against the live validation server; the two EVO-Code tabs captured are Overview and Context (all ten tabs are present in HTML/JS and verified by test and RCP screenshots).
6. **PUT support change in `EvoCodeHttpServer.readBody`** was required because NanoHTTPD stores PUT bodies in a temporary `content` file instead of `postData`; this was implemented and covered by the new real-HTTP test. It is a minimal shared-server transport fix, not a configuration-specific parallel path.
7. **Generated build artifacts** under `plugins/*/target/` and product directories were modified by the required Maven/Tycho builds; they are not hand-edited source changes.

---

## 10. Manual Verification Instructions

1. Build EVO-Code with Java 25:
   ```bash
   cd /home/petr/git/evo-code-221126
   JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -q -DskipTests package
   ```
2. Run the configuration test class:
   ```bash
   JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o verify \
     -Dtest=EvoCodeConfigurationServiceTest -DfailIfNoTests=false
   ```
3. Run the full verification:
   ```bash
   JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o verify
   ```
4. Start the headless EVO-Code server against an isolated data directory (for example `/tmp/opencode/evocode_config_validation`) with `-Devo-code.home=<dir>` and optionally `-Devo-code.enr.endpoint=http://127.0.0.1:<ENR-validation-port>`. Open `http://127.0.0.1:29790/config.html` (port depends on `evo-code-config.json`).
5. Exercise the shared API:
   ```bash
   curl -s http://127.0.0.1:29790/api/v1/config | head
   curl -s -X POST http://127.0.0.1:29790/api/v1/config/negotiate \
     -H 'Content-Type: application/json' \
     -d '{"model":"mimo-oracle","requiredContext":32768,"reservedOutput":4096}'
   ```
6. Verify stale revision save returns HTTP 409 `CONFLICT` and does not change the persisted file.
7. To inspect screenshots, open `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_web/` and `/home/petr/git/enr-221126/config-validation-evidence/screenshots/evocode_rcp/`.

---

## 11. Implementation Status Classification

- **IMPLEMENTED:** Independent EVO-Code configuration service with schema/defaults/profiles/validation/backups/rollback/import/export/effective/diagnostics; OSGi registration; `/api/v1/config*` REST API; shared client methods; Web UI with ten required tabs; RCP ViewPart/panel with ten required tabs; explicit ENR negotiation and conflict ownership.
- **VERIFIED:** Builds; full `./mvnw -o verify` (401 tests, 0 failures, 0 errors, 4 skipped); 6 configuration tests including real HTTP API/client/provider-contract interactions; live cross-system negotiation matrix against real ENR validation server; cross-surface persistence and 409 conflict evidence; Web and RCP screenshots.
- **PARTIALLY VERIFIED:** Real token-level model generation/tool invocation not performed; live model tests remain skipped by default.
- **NOT VERIFIED:** Actual ENR loading of Qwen3-Coder (not present as local GGUF; installed only in Ollama inventory); interactive full Eclipse RCP workbench launch (headless product test and standalone SWT harness used instead).
