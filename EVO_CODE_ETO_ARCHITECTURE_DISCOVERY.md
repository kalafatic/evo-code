# EVO-CODE ETO — Architecture Discovery (Phase 0)

Date: 2026-12-24  
Repository: `/home/petr/git/evo-code-221126`

## 1. Scope

Source-grounded discovery for Engineering Task Orchestration (ETO). No second runtime,
second ToolEngine, second ExecutionService, second SessionService/SessionManager or second
provider router was created. ETO extends the existing bundles below.

## 2. Existing architecture actually found

| Area | Existing authority / source | Reuse by ETO |
|---|---|---|
| Core domain / contracts | `plugins/eu.kalafatic.evocode.core/src/eu/kalafatic/evocode/core/` (`model`, `service`, `event`) | ETO models/contracts added under exported `eu.kalafatic.evocode.core.eto` and `EtoWorkflowService`; existing `EventBus`, `SessionService`, `WorkspaceService`, `InvalidStateTransitionException` reused |
| Session lifecycle | `SessionState`, `SessionExecutor`, `SessionService`, `SqliteSessionService` | ETO task executor submits work through `SessionExecutor`; no second session engine |
| Agent runtime / tools | `ToolEngine`, `ToolContext`, `ToolRegistry`, `ToolCallingAgentLoop`, `MultiAgentRuntime`, `ExecutionService`, `ProcessSandbox` | Implementation tasks run through existing `SessionExecutor`/agent loop; verification commands run through existing `ExecutionService`; tool availability reads existing `ToolRegistry` |
| Provider routing | `RuntimeManager` (`RuntimeRegistry` + `ProviderRegistry`), `ModelRouter`, `OllamaProvider`, `EnrProvider`, `OpenAiCompatibleProvider` | ETO never selects a provider directly; workflow carries optional provider/model into existing `SessionExecutor` routing |
| Persistence | `SqliteDatabaseManager`, `SchemaMigrationService` (V1–V16 before ETO), SQLite services and recovery services | ETO adds forward migration V17 tables and `SqliteEtoWorkflowService`; restart reconciliation in `EtoRecoveryService` uses same DB |
| Events / observability | `EventBus`, `StandardEvent`, `EvoCodeEventType`, `EventLog`, SSE | ETO publishes typed ETO events on existing `EventBus` and persists `eto_events` history; UI uses existing `/api/v1/eto` HTTP API |
| Existing evaluator/verification | `EvaluationEngine`, `DeterministicVerifier`, `VerificationService`, `BuildResultService`, `BuildTool`, `TestTool` | ETO test plan executes via existing `ExecutionService` and persists evidence; no replacement evaluator |
| Memory / process intelligence | `ProcessService`, `StrategyPlanner`, `ExperienceService`, `HandoffService`, `CandidateService` | Left intact; ETO lifecycle/handoff persistence is new ETO tables only (no parallel process store) |
| UI | `plugins/eu.kalafatic.evocode.server/web/` shared web UI; `EvoCodeApi`; `EvoCodeMultiPageEditor` SWT Browser | ETO routes added to existing `EvoCodeApi`; workbench view added as `web/js/eto.js` and navigator item; no standalone UI |
| Sandbox / security | `ProcessSandbox`/`SandboxLauncher` Landlock, role read-only policy, `SessionExecutor` permissions, `ToolEngine` | ETO resource verification and task execution use existing sandbox/roles; ETO resource shortages pause, never bypass permission |

## 3. Relevant existing behaviors verified

- `SessionExecutor` owns asynchronous agent execution, cancellation, timeout, handoff/process
  evidence and existing provider routing.
- `ToolEngine` is the single audited tool invocation authority; `ExecutionService` is the single
  OS process authority (`ExecutionServiceTest` verifies output, timeout, cancellation, process tree).
- `SchemaMigrationService` applies forward-only transactional SQLite migrations; V16 was the
  previous latest schema.
- `SqliteSessionService` supports durable sessions/messages/metadata; `SessionService` is the
  central session authority.
- `RuntimeManager` is the single runtime/provider registry and reads persisted `runtimes.json`.
- `EvoCodeApi` is the single REST dispatch surface with SSE/stream routing and supplier injection.
- Existing web frontend uses `EvoCodeApi` HTTP endpoints and shared `EventBus` SSE; all assets are
  delivered by `StaticContent.BundleEntry`.
- `PersistenceActivator` runs restart recovery services after database migration and before the
  server serves traffic.

## 4. Gaps found before ETO

1. No persisted engineering workflow aggregate spanning requirements → clarification → discovery
   → planning → implementation → verification → acceptance → delivery.
2. No structured requirement identifiers, classification, acceptance-criteria traceability or
   blocking/non-blocking clarification gate.
3. No evidence-based repository/environment/tool discovery tailored for an engineering assignment
   (existing `RuntimeScanner` only scans inference endpoints).
4. No ETO-level resource discovery/allocation/lease manager for CPU/RAM/GPU VRAM/disk/tools.
   Existing runtime capability metadata describes providers, but no task-level allocation exists.
5. No dependency-aware implementation/test task graph with requirement traceability and repair
   tasks; `MultiAgentRuntime` owns delegated subtasks but not a durable multi-invocation workflow.
6. No ETO acceptance engine that requires mandatory requirement coverage and test evidence before
   claiming `COMPLETED`.
7. No ETO HTTP API or workbench view exposing stages, requirements, questions, resources, task
   graph, verification and final report.

## 5. Extension points selected

- **Core**: add `eu.kalafatic.evocode.core.eto` models and `EtoWorkflowService` contract; extend
  `EvoCodeEventType` with ETO event types; extend `EtoState` transition table.
- **Persistence**: add migration V17 ETO tables, `SqliteEtoWorkflowService`, and
  `EtoRecoveryService` called by `PersistenceActivator`.
- **Harness**: add `eu.kalafatic.evocode.harness.eto` engines/orchestrator; reuse existing
  `SessionExecutor`, `ExecutionService`, `ToolRegistry`, `EventBus`, `WorkspaceService`.
- **Server**: add ETO routes in `EvoCodeApi` + supplier wiring in `ServerActivator`; add shared web
  `eto.js` view and navigation; no separate server.
- **Tests**: add `EtoOrchestrationTest`, `EtoSessionIntegrationTest`, UI delivery assertions and
  migration version update.

## 6. Architectural boundaries and risks

- No duplicate ToolEngine/ExecutionService/SessionManager/provider routing is introduced.
- ETO task execution goes through the existing `SessionExecutor`; test execution goes through the
  existing `ExecutionService`.
- Provider/model execution remains independent of ETO; ENR or any configured provider can be used.
- ETO resource leasing is logical reservation over real measured capacity; user source working
  trees and Git repositories are never modified/deleted by ETO resource cleanup.
- Existing simple chat/task flows remain unchanged; ETO is explicit via `/api/v1/eto` or the
  `Engineering (ETO)` view.
