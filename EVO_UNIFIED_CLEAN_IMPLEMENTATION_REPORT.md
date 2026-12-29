# EVO Platform — Unified CLEAN Implementation Report

**Date:** 2026-12-23  
**Applications covered:** EVO-Code (EVO-Code), EVO-Studio (DStudio), ENR  
**Repositories:**
- `/home/petr/git/evo-code-221126`
- `/home/petr/git/evo-studio-221126`
- `/home/petr/git/enr-221126`

**Overall status**
- Implementation: **IMPLEMENTED** in all three applications.
- Build/compile: **VERIFIED** (Java 25; Tycho/OSGi for EVO-Code and EVO-Studio; Maven for ENR).
- Automated isolated CLEAN tests: **VERIFIED** (EVO-Code 5/5; EVO-Studio 9/9 focused, full suite 243/243; ENR 12/12 focused, 121/121 affected; full ENR suite has 2 pre-existing GPU failures).
- Live interactive RCP/Web UI use: **NOT VERIFIED** (no GUI/browser automation run).
- Production user data: **NOT TOUCHED** (all tests used isolated `@TempDir`/temporary stores).
- Git commands: **NONE EXECUTED**.

---

## 1. Storage architecture discovered

### 1.1 EVO-Code (`evo-code-221126`, EVO-Code)

Data root: `-Devo-code.home` or `~/.evo-code`.

| Store | Location | Contents |
|---|---|---|
| SQLite DB | `<dataDir>/evo-code.db` | schema v16: workspaces, repositories, sessions, messages, tool_calls, agent_runs, events, change_sets/files, reviews, verifications, build_results, process_executions, processes, strategies, decisions, handoffs, delegations, experiences, model_performance, candidates, interventions, attachments |
| Core config | `<dataDir>/evo-code-config.json` | single global runtime configuration |
| Secrets | `<dataDir>/secret.key`, `<dataDir>/secrets.enc` | encrypted vault keys (e.g., `runtime.<id>.authToken/apiKey`) |
| Agents settings | `<dataDir>/agents.json` | custom agents + default agent |
| Profiles settings | `<dataDir>/profiles.json` | custom conversation profiles + default profile |
| Runtimes settings | `<dataDir>/runtimes.json` | runtime registrations (ENR/Ollama/OpenAI), default runtime/model |
| Harnesses settings | `<dataDir>/harnesses.json` | default harness + enablement overrides |
| EVO-Code config | `<dataDir>/evo-code/config/evo-code-config.json` | providers, model aliases/routes, agents, profiles, generation/orchestration settings + backups under `config/backups/` |
| Attachments | `<dataDir>/attachments/<uuid>` | attachment content files |
| Candidate worktrees | `<dataDir>/candidates/<id>` | application-owned isolated candidate copies |
| Workspaces/repos on disk | arbitrary configured roots / repo `localPath` | **user-owned source repositories/Git working trees (never deleted)** |
| MCP/ENR models | external ENR service (`/api/v1/models/...`) | EVO-Code stores **no local model files or EVO model registrations** |

### 1.2 EVO-Studio (`evo-studio-221126`, DStudio)

Config root: `-Ddstudio.config.dir` or `~/.dstudio`.

| Store | Location | Contents |
|---|---|---|
| SQLite DB | `<configDir>/dstudio.db` | schema v6: harnesses/harness_state/harness_config, projects, executions/execution_events/execution_idempotency, reviews/review_files, inference_engines/inference_engine_state/inference_engine_config, inference_sessions/inference_messages, agent_profiles/agent_profile_state, execution_configs, execution_snapshots |
| Global properties | `<configDir>/dstudio.properties` | single global configuration |
| Secrets | `<configDir>/secrets.key`, encrypted `*_config.config_json` | encrypted provider/harness secrets |
| OpenCode run dirs | `<configDir>/harness-runs/<taskId>/` | application-owned hermetic harness run caches |
| Eclipse workspace/EGit | `~/.dstudio/workspace` | IDE workspace metadata; external EGit repositories |
| Model ownership | none in DStudio | delegates model management to ENR via `/api/models`; no EVO model registry or model files |

### 1.3 ENR (`enr-221126`)

Data root: `~/.enr` (or configured bootstrap values).

| Store | Location | Contents |
|---|---|---|
| ENR config | `<dataDir>/config/enr-config.json` | owner/revision/schema; runtime, context, generation, tools, security; `models.profiles`, `profiles`, `providers`, permissions |
| Config backups | `<dataDir>/config/backups/enr-config-*.json` | pre-save/pre-reset/pre-rollback backups |
| Provider registry | `<dataDir>/state.json` | provider settings/API keys; now persists `created_at`/`updated_at` |
| Model registrations | `<modelsDir>/<id>/manifest.json` | `owner` (authoritative ENR ownership marker), `updated_at`, `installed_at`, source, digest, size, format, metadata |
| Model artifacts | `<modelsDir>/<id>/<id>.<gguf|evo>` | ENR-owned model files |
| External/Ollama models | configured `modelDirectories`, `~/.ollama/models`, `/usr/share/ollama/.ollama/models` | **read-only discovered; never deleted** |
| Migration journal | `<dataDir>/model-migrations/*.json` | resumable/terminal Ollama→ENR migration history |
| Migration staging | `<modelsDir>/.imports/*.gguf` | staged migration artifacts |
| Download history | `<dataDir>/model-download-jobs.json` | download jobs (active + terminal) |
| Downloads/temp | `<modelsDir>/**/*.part`, config `*.corrupt-*`, `*.tmp-*` | application-owned partial/temp files |
| Sessions/chats/projects/repos | none persisted | sessions are in-memory only; no project/repository registry |
| Logs/systemd | `<logDir>/enr.log`, unit files | active runtime logs; intentionally not deleted |

---

## 2. Cleanup service design (common contract)

All three applications expose the same logical CLEAN contract (`preview → explicit confirm → execute → verify → manifest`) and the same semantics.

### 2.1 Categories and scopes

- **Categories:** `SETTINGS`, `SESSIONS`, `CHATS`, `PROJECTS`, `REPOSITORY_REGISTRATIONS`, `EVO_MODEL_REGISTRATIONS`, `EVO_MODEL_ARTIFACTS`, `CACHES`.
- **Scopes:** `GLOBAL`, `SETTINGS`, `SESSIONS_CHATS`, `PROJECTS`, `REPOSITORIES`, `EVO_MODELS`.
- `GLOBAL` applies the complete policy; context scopes clean only their relevant domain (plus dependent records required for consistency).
- Context surfaces:
  - sessions/chats → `SESSIONS_CHATS`
  - projects → `PROJECTS`
  - repositories → `REPOSITORIES`
  - EVO models → `EVO_MODELS`
  - main menu → `GLOBAL`.

### 2.2 Preview / execute contract

Preview JSON (also persisted as a `PREVIEW` manifest):
```json
{
  "application": "EVO-CODE|DSTUDIO|ENR",
  "operationId": "clean-...",
  "generatedAt": "ISO-8601",
  "scope": "GLOBAL",
  "settingsRetention": 10,
  "planHash": "sha256",
  "categories": [
    {
      "category": "SETTINGS",
      "found": 14,
      "retained": 10,
      "toDelete": 4,
      "blocked": 0,
      "excluded": 0,
      "items": [
        {
          "category": "SETTINGS",
          "subCategory": "agents",
          "objectId": "agent-12",
          "originalStorageLocation": "...",
          "sizeBytes": 0,
          "updatedAtMillis": 1768262400000,
          "action": "RETAIN|DELETE|BLOCK|EXCLUDE",
          "reason": "..."
        }
      ]
    }
  ]
}
```
- `found = retained + toDelete + blocked + excluded`.
- Execute requires `confirm=true` and an existing preview manifest for the operationId; unknown/unconfirmed execution is rejected.
- Execution re-plans live state, is repeatable/idempotent, verifies remaining deletions and persistent-store integrity, and writes a final manifest.
- A completed same-operation execute returns the prior result safely; interrupted `PREVIEW`/`RUNNING`/`PARTIAL`/`FAILED` manifests can be retried.
- Manifests are stored at:
  - EVO-Code: `<dataDir>/cleanup/manifests/<operationId>.json`
  - EVO-Studio: `<configDir>/cleanup/manifests/<operationId>.json`
  - ENR: `<dataDir>/clean/manifests/<operationId>.json`
- Manifest per-entry fields: object category, sub-category, object ID, original storage location, size, updatedAtMillis, action taken, result, failure reason. Manifests do not contain conversation content, model data or secrets/API keys.

### 2.3 Retention policy

- Keep exactly the **10 newest** entries per applicable settings category/sub-category.
- Sort by authoritative `updatedAt` descending; ties break deterministically by stable identifier ascending.
- Timestamp parsing accepts ISO-8601 and epoch-millisecond values/strings.
- Missing/invalid `updatedAt` fallback: valid `createdAt`/`created_at`, otherwise epoch `0` (oldest).
- If fewer than 10 entries exist, all are retained.
- Protected built-in/active runtime entries (e.g., ENR built-in profiles/providers, EVO-Code built-in providers/agents/profiles, active defaults/selection) are retained with an explicit reason and do not consume the 10-entry user-entry retention budget; removed default selections are cleared/repointed instead of leaving dangling references.
- Dry preview is read-only; only execute mutates data.

### 2.4 Deletion and safety rules

- Sessions/chats: delete obsolete saved sessions, messages, executions, reviews, events, tool calls, candidates/worktrees and orphan metadata; active sessions/executions and their messages are reported BLOCK and retained.
- Project/repository registrations: delete obsolete application registrations and associated application-owned metadata/history; **never** delete user source trees, `.git` directories, repository working trees or Eclipse/EGit repositories. No Git cleanup commands are run.
- EVO models (ENR): delete only obsolete **ENR-owned** registrations/artifacts proven by explicit authoritative ownership metadata (`owner="ENR"`), matching registration directory, containment inside ENR `modelsDir` and no symlink escape. Legacy/unowned/external/local-scan/Ollama models are preserved and reported EXCLUDE; digest-shared models are preserved BLOCK; models with active inference sessions/streams or referenced by active model configuration are BLOCK; loaded idle ENR-owned obsolete models are safely unloaded and close/VRAM release verified before deletion.
- EVO-Code/DStudio hold no local EVO model stores; their EVO model categories are reported with zero deletions (EVO-Code explicitly reports the ENR-owned boundary as EXCLUDE). Non-EVO models are never modified.
- Caches: only application-owned paths with strict containment/normalized roots (EVO-Code attachments/candidate worktrees/config temp; EVO-Studio `harness-runs`; ENR `.part`/staging/migration temp/config corrupt/temp). No broad wildcard deletion.
- SQLite operations use transactions; EVO-Code/EVO-Studio run cleanup SQL on fresh connections in one transaction, and verify `PRAGMA integrity_check = ok`. DB references are removed before exclusively owned files.
- All applications preserve existing Architecture: EVO-Code OSGi bundles/manual service registration; EVO-Studio core/infrastructure/teip/ui layering with coordinator wiring; ENR plain Maven service/facade + HTTP API. No Spring/Node/Python, no duplicate cleanup engine.

---

## 3. Exact categories and stores affected

| Category | EVO-Code | EVO-Studio | ENR |
|---|---|---|---|
| SETTINGS | `agents.json` (10 newest custom), `profiles.json` (10%), `runtimes.json` (10% + orphan vault credentials), `harnesses.json` (10%), `evo-code-config.json` maps (`providers`, `profiles`, `agents`, `models.aliases` + orphan route mappings) with protected built-ins; EVO-Code config backups keep 10 newest; `evo-code-config.json` retained single docs | `execution_configs` (10 newest per scope GLOBAL/PROJECT/TASK), `agent_profiles` (10 newest + default clear), `harnesses` (10 newest + config/selection cleanup), `inference_engines` (10 newest + config/selection cleanup), orphan harness/engine configs; `dstudio.properties` retained | `enr-config.json` `profiles` (built-in/active protected), `models.profiles` (`default` protected), `providers` (`native`/`ollama` protected) keep 10 newest; config backups 10 newest; `ProviderRegistry state.json` providers 10 newest (redacted) |
| SESSIONS | Non-active sessions deleted; session-scoped events/processes/strategies/decisions/experiences/model_performance/candidates cleanup; active sessions BLOCK | Non-active executions + execution_events/idempotency/snapshots/reviews/review_files deleted; active executions BLOCK; orphan rows cleaned | No persisted sessions; live in-memory sessions reported BLOCK/excluded, no deletion |
| CHATS | Messages of obsolete sessions deleted; active session messages BLOCK; orphan messages cleaned; session attachment rows/content cleaned | Non-active inference_sessions + inference_messages deleted; active sends BLOCK; orphan messages cleaned | No persisted chats; found 0 |
| PROJECTS | Workspaces (project registrations) without active sessions deleted; active-session workspaces BLOCK; working trees untouched | `projects` rows without active execution references deleted; project-linked non-active history/config cleaned; active-project references BLOCK; actual working trees untouched | No project registry; found 0 |
| REPOSITORY_REGISTRATIONS | `repositories` rows deleted with obsolete projects or standalone `REPOSITORIES` scope (active workspace repos BLOCK); metadata only; Git working trees untouched | No repository store; found 0 (EGit/workspace untouched) | No repository registry; found 0 |
| EVO_MODEL_REGISTRATIONS | No local EVO model store; ENR-owned boundary reported EXCLUDE | No local EVO model store; found 0 (delegated to ENR) | ENR-owned manifests beyond 10 newest valid registrations deleted; orphans deleted; unowned/external/Ollama/shared/active blocked or excluded |
| EVO_MODEL_ARTIFACTS | No local EVO model files; ENR-owned boundary EXCLUDE | No local EVO model files; found 0 | ENR-owned artifacts deleted only with their obsolete registrations after safe unload; all others preserved |
| CACHES | Orphan attachment content files, session candidate worktrees/orphan candidate dirs, config corrupt/stale temp files | Orphaned/obsolete `harness-runs` subdirectories (contained, non-symlink, not active) | Terminal download history, terminal migration journals, unreferenced `.imports` staging, inactive `.part` files, config corrupt/stale temp, stale migration temp |

### Persistence format changes
- **ENR:** `ModelManifest` gained explicit `owner` + `updatedAt` (written `"ENR"` by ENR registration methods; legacy/unowned preserved as excluded). `Provider` gained `updatedAt` and restores persisted metadata on reload. New `EnrConfigurationService.deleteBackup`, `ModelManagementService.clearTerminalDownloads`, `ModelMigrationJournal.delete`.
- **EVO-Code:** no schema migration; JSON files preserve unknown/updatedAt fields via tree-based cleanup, registry `reload()` seams added for agents/profiles/runtimes/harnesses; `EvoCodeConfigurationService.deleteBackup`.
- **EVO-Studio:** no schema migration; new `SqliteDatabaseManager.openConnection()` for transactional cleanup; `HarnessStore.deleteConfiguration` and `InferenceEngineStore.deleteConfiguration`, `InferenceService.isActive`.

---

## 4. Modified files

### EVO-Code

New:
- `plugins/eu.kalafatic.evocode.core/src/eu/kalafatic/evocode/core/service/CleanupCategory.java`
- `.../CleanupScope.java`
- `.../CleanupAction.java`
- `.../CleanupItem.java`
- `.../CleanupCategorySummary.java`
- `.../CleanupPreview.java`
- `.../CleanupItemResult.java`
- `.../CleanupExecutionResult.java`
- `.../CleanupManifestSummary.java`
- `.../CleanupService.java`
- `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeCleanupService.java`
- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/clean/CleanSupport.java`
- `plugins/eu.kalafatic.evocode.server/web/js/clean.js`
- `tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/server/UnifiedCleanServiceTest.java`

Modified:
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/agent/AgentRegistry.java`
- `.../agent/DefaultAgentRegistry.java`
- `.../profile/ProfileRegistry.java`
- `.../profile/DefaultProfileRegistry.java`
- `.../runtime/RuntimeRegistry.java`
- `.../runtime/DefaultRuntimeRegistry.java`
- `.../runtime/RuntimeManager.java`
- `.../system/EvoCodeConfigurationService.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/registry/HarnessRegistry.java`
- `.../registry/DefaultHarnessRegistry.java`
- `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeApi.java`
- `.../internal/ServerActivator.java`
- `plugins/eu.kalafatic.evocode.client/src/eu/kalafatic/evocode/client/EvoCodeApiClient.java`
- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/EvoCodeActionBarAdvisor.java`
- `.../views/SessionsView.java`
- `.../views/SessionNavigatorView.java`
- `.../views/WorkspaceExplorerView.java`
- `.../views/ModelsView.java`
- `plugins/eu.kalafatic.evocode.server/web/index.html`
- `.../web/settings.html`
- `.../web/js/app.js`
- `.../web/js/explorer.js`
- `.../web/js/sessions.js`
- `.../web/js/runtimes.js`
- `.../web/js/models.js`

### EVO-Studio

New:
- `plugins/eu.kalafatic.dstudio.core/src/eu/kalafatic/dstudio/core/clean/{CleanCategory,CleanScope,CleanAction,CleanItem,CleanCategorySummary,CleanPreview,CleanItemResult,CleanExecutionResult,CleanManifestSummary,CleanupService}.java`
- `plugins/eu.kalafatic.dstudio.infrastructure/src/eu/kalafatic/dstudio/infrastructure/clean/DStudioCleanupService.java`
- `plugins/eu.kalafatic.dstudio.teip/src/eu/kalafatic/dstudio/teip/server/CleanHttpHandler.java`
- `plugins/eu.kalafatic.dstudio.ui/src/eu/kalafatic/dstudio/ui/handlers/CleanHandler.java`
- `tests/eu.kalafatic.dstudio.tests/src/eu/kalafatic/dstudio/tests/CleanupFixture.java`
- `.../CleanupServiceTest.java`
- `.../CleanHttpAndLifecycleTest.java`

Modified:
- `plugins/eu.kalafatic.dstudio.core/META-INF/MANIFEST.MF`
- `.../core/inference/InferenceService.java`
- `.../core/inference/DefaultInferenceService.java`
- `.../core/store/HarnessStore.java`
- `.../core/store/InferenceEngineStore.java`
- `.../core/harness/DefaultHarnessRegistry.java`
- `.../core/inference/DefaultInferenceEngineRegistry.java`
- `plugins/eu.kalafatic.dstudio.infrastructure/META-INF/MANIFEST.MF`
- `.../infrastructure/config/DStudioPaths.java`
- `.../infrastructure/persistence/SqliteDatabaseManager.java`
- `.../persistence/SqliteHarnessStore.java`
- `.../persistence/SqliteInferenceEngineStore.java`
- `plugins/eu.kalafatic.dstudio.teip/src/eu/kalafatic/dstudio/teip/server/DStudioServer.java`
- `plugins/eu.kalafatic.dstudio.application/src/eu/kalafatic/dstudio/application/lifecycle/DStudioLifecycleCoordinator.java`
- `plugins/eu.kalafatic.dstudio.ui/src/eu/kalafatic/dstudio/ui/DStudioUiPlugin.java`
- `plugins/eu.kalafatic.dstudio.ui/plugin.xml`
- `plugins/eu.kalafatic.dstudio.teip/web/index.html`
- `.../web/common.js`
- `.../web/app.js`
- `.../web/settings.html`
- `.../web/settings.js`

### ENR

New:
- `enr-manager/src/main/java/ai/enr/manager/clean/CleanupService.java`
- `enr-manager/src/main/java/ai/enr/manager/clean/TimestampParser.java`
- `enr-server/src/main/java/ai/enr/server/CleanApiHandlers.java`
- `enr-tests/src/test/java/ai/enr/tests/CleanupServiceTest.java`

Modified:
- `enr-manager/src/main/java/ai/enr/manager/EnrManager.java`
- `.../store/ModelManifest.java`
- `.../store/ModelStore.java`
- `.../provider/Provider.java`
- `.../config/EnrConfigurationService.java`
- `.../models/ModelManagementService.java`
- `.../migration/ModelMigrationJournal.java`
- `.../migration/ModelMigrationJournalEntry.java`
- `enr-server/src/main/java/ai/enr/server/EnrServer.java`
- `.../server/WebUiHandler.java`
- `enr-server/src/main/resources/web/index.html`
- `.../web/app.js`
- `enr-rcp/src/main/java/ai/enr/rcp/EnrConfigClient.java`
- `.../rcp/EnrConfigurationApp.java`

---

## 5. UI surfaces

### EVO-Code
- **RCP main menu:** top-level `CLEAN` menu with `CLEAN…` action invoking the shared backend preview/confirm/execute API (`EvoCodeActionBarAdvisor`).
- **RCP context menus:** Sessions/Session Navigator → `CLEAN…` (`SESSIONS_CHATS`); Workspace Explorer workspace → `CLEAN…` (`PROJECTS`), repository → `CLEAN…` (`REPOSITORIES`); Models → `CLEAN…` (`EVO_MODELS`).
- **RCP preview dialog:** category table + exact item IDs/locations/sizes/blocked/excluded reasons + explicit confirm + report.
- **Web main menu:** topbar `CLEAN` action; settings Persistence card `CLEAN` button.
- **Web context menus:** session context `CLEAN…` (`SESSIONS_CHATS`), workspace `CLEAN…` (`PROJECTS`), repository `CLEAN…` (`REPOSITORIES`), installed model row `CLEAN…` (`EVO_MODELS`), runtime `CLEAN…` (`SETTINGS`).
- **Web preview modal:** category table, exact details, explicit confirm, report/manifest path; refreshes workspace data after completion.

### EVO-Studio
- **RCP:** main menu `CLEAN` (plugin.xml), command `eu.kalafatic.dstudio.command.clean`, popup contributions for Project Explorer (`PROJECTS`), Inference Workspace (`SESSIONS_CHATS`), Model Manager/Inference (`EVO_MODELS`), Harness/Agents (`SETTINGS`); preview table/detail/confirm/report handler.
- **Web:** header More menu `CLEAN`, Manage navigation `CLEAN`; session context `CLEAN Sessions`; model view `CLEAN EVO Models`; Settings `CLEAN Projects` and global `CLEAN`; shared preview/confirm/report modal in `common.js`.

### ENR
- **RCP (standalone SWT):** `CLEAN` menu bar with global/EVO-model preview/manifest actions, toolbar `CLEAN` button, CLEAN tab with preview/category/detail/confirmation/report tables, table context menu CLEAN action.
- **Web:** main navigation `CLEAN` (`#clean`), full CLEAN page with scope selection, preview table, exact item details/reasons, explicit Confirm and Execute, result report, manifest viewer; CLEAN actions in Models table and Model Manager installed-model context menus.

---

## 6. Tests and results

### EVO-Code (`evo-code-221126`)

Commands (Java 25):
```bash
./mvnw -o -B verify -Dtest=UnifiedCleanServiceTest
./mvnw -o -B verify -Dtest='UnifiedCleanServiceTest,AgentRegistryTest,RuntimeRegistryTest,RuntimeStoreManagerTest,EvoCodeConfigurationServiceTest,ProviderRegistryAndRoutingTest,PersistenceRoundTripTest,SessionLifecycleManagementTest,AttachmentPersistenceTest'
./mvnw -o -B verify -Dtest='FrontendDeliveryTest,OsgiWiringTest,ModelManagementApiTest,EvoCodeApiClientTest'
```
Results:
- `UnifiedCleanServiceTest`: **5/5 PASS**
- Combined CLEAN + settings/persistence regression: **50/50 PASS**
- OSGi/frontend/client regression: **27/27 PASS**

Coverage: settings retention 10 + invalid/missing timestamp fallback + tie-break + fewer than 10; EVO config providers/profiles/agents/aliases/backups retention; sessions/chats/projects/repositories deletion; active session/workspace/repo blocking; actual `.git`/source tree preservation; attachment/candidate/orphan cleanup; SQLite integrity; repeated CLEAN; interrupted preview retry; post-clean project/session creation.

### EVO-Studio (`evo-studio-221126`)

Commands:
```bash
./mvnw -o -B verify -Dtest='CleanupServiceTest,CleanHttpAndLifecycleTest'
./mvnw -o -B verify   # executed by implementation worker
```
Results:
- Focused CLEAN tests re-run by coordinator: **9/9 PASS** (`CleanupServiceTest` 8, `CleanHttpAndLifecycleTest` 1)
- Full reactor suite: **243 tests run, 0 failures, 0 errors, 0 skipped — BUILD SUCCESS**

Coverage: 10-entry retention across execution_configs scopes/agent_profiles/harnesses/engines; ties/fallback; orphan config cleanup; cascades and active execution/inference blocking; Git working tree preservation; project cleanup; cache containment/symlink/active protection; SQLite integrity; manifest PREVIEW/retry/completed idempotency; HTTP confirm requirements/manifests; coordinator restart + server readiness + new session/project/engine discovery.

### ENR (`enr-221126`)

Commands:
```bash
mvn -B -pl enr-tests -am test -Dtest=CleanupServiceTest -Dsurefire.failIfNoSpecifiedTests=false
mvn -B -pl enr-manager,enr-server,enr-tests -am test -Dtest='CleanupServiceTest,EnrConfigurationServiceTest,ConfigApiIntegrationTest,ManagerTest,ModelStoreForceRemoveTest,ModelManagementServiceTest,TwoModeRoutingTest,OllamaModelDiscoveryTest,OllamaMigrationTest,ModelManagementHttpTest,WebControlCenterCorsTest,ProviderErrorPropagationTest' -Dsurefire.failIfNoSpecifiedTests=false
mvn -B -pl enr-manager,enr-server,enr-tests -am test
```
Results:
- `CleanupServiceTest`: **12/12 PASS** (re-run by coordinator)
- Affected regression set: **121/121 PASS**
- Full requested module test run: **473 run, 2 failures, 96 skipped**. Both failures are pre-existing GPU allocation tests in `GpuAllocationLifecycleTest.failedQ8RepackRollsBackRawAllocation` and `repeatedOomRecoveryKeepsBackendUsable`; no GPU/runtime/compute code was modified by CLEAN.

Coverage: settings retention/ties/fallback/protected entries; backups retention; provider registry retention/secret redaction/reload restoration; strict ENR model ownership/retention/artifacts; external/Ollama/legacy/unowned/shared-digest preservation; symlink/path escape; active session/active config blocking; safe unload/close before model deletion; cache temp/staging/download/migration cleanup; manifest no-secret/content check; API preview/auth/confirm/idempotent/retry.

---

## 7. Limitations and remaining issues

1. **Live UI interaction not verified:** RCP dialogs/menus and Web CLEAN pages were compiled and the backend/HTTP flow tested, but no interactive Eclipse Workbench or browser E2E automation was executed.
2. **EVO-Code EVO model categories:** EVO-Code owns no local EVO model store/artifacts; its EVO model rows explicitly report the ENR boundary as EXCLUDE. EVO model deletion is performed by ENR CLEAN.
3. **EVO-Code settings timestamp fallback:** existing agents/profiles/runtimes/harnesses JSON entries lack `updatedAt`; cleanup supports optional `updatedAt`/`createdAt` fields and deterministic fallback (0, id ascending). Existing files keep their content; new fields are preserved when present.
4. **EVO-Code/EVO-Studio direct cleanup of settings files/DB:** implemented as one backend CLEAN service per product (EVO-Code in server bundle; DStudio in infrastructure wired through coordinator) and reused by all UI surfaces; no second engine per application. Registry reload hooks are invoked after JSON cleanup for agents/profiles/runtimes/harnesses.
5. **ENR strict ownership means legacy manifests without explicit `owner="ENR"` are preserved/excluded** per the strict ownership requirement; re-registration through current ENR creates authoritative `owner="ENR"` metadata. Documents/legacy models are not inferred from location/extension.
6. **Pre-existing GPU failures:** two `GpuAllocationLifecycleTest` failures remain in ENR full suite; unrelated to CLEAN and reproduced independently.
7. **Protected entries and retention count:** built-in/active runtime entries are retained with explicit reasons and excluded from the 10-user-entry retention budget; they remain operational dependencies.
8. **Context scope reductions:** `CACHES` cleanup is performed in `GLOBAL` (and dependent session cleanup); no dedicated `CACHES` scope in the family contract.
9. **Repository cleanup:** only application registrations/metadata are deleted; no user working trees, `.git` directories, clones or Git cleanup commands are ever performed by CLEAN.
10. **Production data untouched:** no production `~/.evo-code`, `~/.dstudio`, `~/.enr` or user repositories were mutated during implementation/testing.

---

## 8. Example cleanup report

Example preview/execute response shape (EVO-Code GLOBAL, abbreviated):
```json
{
  "application": "EVO-CODE",
  "operationId": "clean-20261223-075034-12ab34cd",
  "scope": "GLOBAL",
  "settingsRetention": 10,
  "categories": [
    {
      "category": "SETTINGS",
      "found": 14,
      "retained": 10,
      "toDelete": 4,
      "blocked": 0,
      "excluded": 0,
      "items": [
        {"category":"SETTINGS","subCategory":"agents","objectId":"agent-12",
         "originalStorageLocation":"/tmp/.../agents.json#agents/agent-12",
         "action":"RETAIN","reason":"within the 10 newest agents.json entries"}
      ]
    },
    {
      "category": "SESSIONS",
      "found": 2,
      "retained": 0,
      "toDelete": 1,
      "blocked": 1,
      "excluded": 0,
      "items": [
        {"category":"SESSIONS","subCategory":"sessions","objectId":"active-session-id",
         "location":"evo-code.db#sessions/active-session-id","action":"BLOCK",
         "reason":"active session (RUNNING) — not deleted"}
      ]
    },
    {
      "category": "EVO_MODEL_REGISTRATIONS",
      "found": 1,
      "retained": 0,
      "toDelete": 0,
      "blocked": 0,
      "excluded": 1,
      "items": [
        {"category":"EVO_MODEL_REGISTRATIONS","subCategory":"enr-owned",
         "objectId":"enr-model-registrations","location":"ENR runtime (not EVO-Code-owned)",
         "action":"EXCLUDE",
         "reason":"EVO model ownership belongs to ENR; EVO-Code holds no local EVO model registrations"}
      ]
    }
  ]
}
```
Example execute result:
```json
{
  "operationId": "clean-20261223-075034-12ab34cd",
  "application": "EVO-CODE",
  "status": "COMPLETED",
  "manifestPath": "/tmp/.../cleanup/manifests/clean-20261223-075034-12ab34cd.json",
  "items": [
    {"category":"SESSIONS","objectId":"old-session-id","action":"DELETE",
     "result":"DELETED","failureReason":""},
    {"category":"PROJECTS","objectId":"obsolete-ws-id","action":"DELETE",
     "result":"DELETED","failureReason":""}
  ]
}
```

---

## 9. Final status

- **IMPLEMENTED:** unified CLEAN contract, preview/execute/manifest, retention 10 per settings category, sessions/chats/projects/repositories/EVO model/cache cleanup, strict ENR model ownership, RCP and Web CLEAN surfaces in EVO-Code/EVO-Studio/ENR.
- **VERIFIED:** Java 25 builds; isolated CLEAN/HTTP/lifecycle/regression tests (EVO-Code 5 + 50 + 27; EVO-Studio 9 focused + 243 full suite; ENR 12 focused + 121 affected).
- **PARTIALLY VERIFIED / NOT VERIFIED:** live interactive RCP/Web UI behavior and production-sized data runs were not executed.
- **SAFETY:** all tests isolated in temporary directories; no Git commands; no production user data or external/Ollama models deleted.
