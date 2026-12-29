# EVO-CODE ETO — Implementation Plan (Phase 1)

Date: 2026-12-24  
Repository: `/home/petr/git/evo-code-221126`

## 1. Target architecture

ETO is an orchestration layer over the existing EVO-Code runtime:

```text
Assignment
  -> EtoRequirementsEngine (requirements, classification, clarity/ambiguity gate)
  -> Clarification gate (persisted WAITING_FOR_USER until blocking answers)
  -> EtoDiscoveryEngine (repository/environment/tools evidence via WorkspaceService/ToolRegistry/EtoResourceManager)
  -> EtoResourceManager (measured CPU/RAM/GPU/disk/tool capacity; durable leases; release/recovery)
  -> EtoPlanner (business analysis, technical design, dependency-aware tasks, test plan, acceptance criteria)
  -> EtoOrchestrator (persisted EtoState machine, iterations, repair tasks, acceptance, report)
       -> EtoTaskExecutor default SessionEtoTaskExecutor -> existing SessionExecutor/agent loop
       -> EtoVerificationRunner default ProcessEtoVerificationRunner -> existing ExecutionService
  -> SqliteEtoWorkflowService (V17 SQLite tables; EtoRecoveryService on startup)
  -> EvoCodeApi /api/v1/eto + web/js/eto.js workbench view
```

## 2. Component responsibilities / extension points

| Component | Bundle | Responsibility |
|---|---|---|
| `EtoState`, `EtoStage`, ETO records | core | explicit persisted states/stages and transition validation; requirement/task/test/lease/acceptance/workflow model |
| `EtoWorkflowService` | core | durable ETO store contract (requirements, clarifications, tasks, tests, leases, acceptance, events) |
| `SqliteEtoWorkflowService` + V17 migration | persistence | SQLite persistence over existing `SqliteDatabaseManager` |
| `EtoRecoveryService` | persistence | restart reconciliation: active workflows -> PAUSED with reason; RUNNING tasks -> PENDING; stale leases released |
| `EtoRequirementsEngine` | harness | requirement IDs, classification, acceptance criteria extraction, blocking/non-blocking ambiguity detection |
| `EtoDiscoveryEngine` | harness | actual repository/build/test/module/TODO/evidence scan; environment/tools snapshot |
| `EtoResourceManager` | harness | measured CPU/RAM/GPU VRAM/disk/tool discovery, allocation, contention checks, durable leases, release/expiry |
| `EtoPlanner` | harness | business analysis, technical design, task DAG, requirement-test traceability, acceptance criteria |
| `EtoTaskExecutor` / `SessionEtoTaskExecutor` | harness | executes ETO tasks via existing `SessionExecutor` and waits for existing runtime completion |
| `EtoVerificationRunner` / `ProcessEtoVerificationRunner` | harness | executes planned test commands via existing `ExecutionService`; honest PASSED/FAILED/NOT_VERIFIED statuses |
| `EtoRecoveryPolicy` | harness | failure classification and bounded retry/approval policy |
| `EtoOrchestrator` | harness | stages, clarification gate, resource-aware execution, repair loop, parallel-safe batches, acceptance, delivery report |
| `EtoReportBuilder` | harness | generates final report exclusively from persisted evidence |
| `EvoCodeApi` `/api/v1/eto` | server | create/list/detail/run/pause/resume/cancel/answer/requirements/tasks/tests/resources/acceptance/report/events |
| `web/js/eto.js` | server web UI | workflow overview, requirements, clarification/approval controls, task graph, verification, resources, acceptance, report |
| ETO tests | tests | E2E-01..10, state machine, persistence/restart, resource contention/expiry, real SessionExecutor integration, UI delivery |

## 3. Phases and acceptance mapping

- Phase 2 (Requirements/Clarification): `EtoRequirementsEngine`, `WAITING_FOR_USER` gate,
  assumptions; acceptance via E2E-02/E2E-03 and REQ-01..03.
- Phase 3 (Persistent foundation): V17 schema, state machine, store, recovery; acceptance via
  transition tests, persistence reopen and E2E-08.
- Phase 4 (Discovery/Resources): `EtoDiscoveryEngine`, `EtoResourceManager`; acceptance via
  E2E-04/E2E-05, resource contention/expiry tests, DISC-01/02, RES-01..03.
- Phase 5 (Business/Design): planner document generation; acceptance via non-empty persisted
  business analysis and technical design in completed workflow/report.
- Phase 6 (Plan/Test): DAG planner and test plan traceability; acceptance via task IDs,
  dependencies, mandatory requirement coverage tests.
- Phase 7 (Incremental execution): `EtoOrchestrator` + `SessionEtoTaskExecutor`; acceptance via
  E2E-01/E2E-07 and real `EtoSessionIntegrationTest` (existing SessionExecutor).
- Phase 8 (Recovery/resume): `EtoRecoveryPolicy`, repair tasks, `EtoRecoveryService`; acceptance
  via E2E-06/E2E-08/E2E-10.
- Phase 9 (Acceptance/UI/API): `stepAcceptance`, `/api/v1/eto`, `eto.js`; acceptance via
  acceptance evidence, API smoke and UI delivery tests.
- Phase 10 (E2E validation): `EtoOrchestrationTest` covering all 10 mandatory scenarios.

## 4. Risks and mitigations

- Deterministic planning/requirements are rule-based (no extra model dependency); LLM agents are
  used for implementation through existing runtime, preserving provider independence.
- Resource reservations are logical leases over measured capacity; GPU requests never granted
  without measured free VRAM.
- Parallel batches only run when task ownership is explicitly disjoint (repository or modules);
  otherwise tasks serialize.
- Simple chat remains lightweight; ETO is explicit and persisted, avoiding forced heavyweight
  overhead for ordinary prompts.
- Existing persistence/migrations are forward-only; V17 adds tables without altering existing
  tables.
