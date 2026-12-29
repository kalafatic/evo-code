# EVO-CODE Architecture Baseline

## Executive Summary

This document describes the actual implementation of the EVO-CODE platform as it exists in the repository. The platform is a shared AI-assisted engineering harness designed to provide autonomous coding capabilities across multiple access modes.

## Actual Architecture

### Core Components

EVO-CODE implements a layered architecture with one shared core and multiple access modes:

```
PRESENTATION      EVO-Code RCP (SWT/JFace)   |   EVO-Code Web (HTML/CSS/JS)   |   HTTP API clients
APPLICATION       Session AppSvc · Agent AppSvc · Repository AppSvc · Config Svc · Execution AppSvc · Review/Change Svc
DOMAIN/HARNESS    AgentEngine · OrchestrationEngine · ContextEngine · ToolEngine · CodingEngine ·
                  LanguageTooling SPI · GitEngine · WorkflowEngine · ExecutionEngine · EventEngine
INFRASTRUCTURE    LLM Providers · JDT/Eclipse integration · JGit · SQLite · Filesystem · NanoHTTPD ·
                  SSE · External tool adapters
```

### OSGi Bundle Structure

The platform is organized into the following core bundles:

| Bundle | Responsibility | Depends on | Headless-safe |
|---|---|---|---|
| `eu.kalafatic.evocode.core` | Domain model, session/execution state machines, event model, lifecycle, service contracts, `LanguageTooling` SPI (interfaces only), port registry, logging | OSGi, `org.eclipse.core.runtime`, sqlite-jdbc (only in persistence impls — no, see below) | Yes (no SWT) |
| `eu.kalafatic.evocode.config` | Provider SPI (`LlmProvider`), provider registry, model registry, role-based model routing, credential vault (encrypted at rest), git accounts, central configuration | `evo-code.core` | Yes |
| `eu.kalafatic.evocode.repositories` | Workspace model (multi-repo), repository registry, JGit-based GitEngine, access policies, cross-repo context | `evo-code.core` | Yes |
| `eu.kalafatic.evocode.persistence` | SQLite schema + migrations, `Sqlite*Repository`s, filesystem artifact store, retention/backup | `evo-code.core`, sqlite-jdbc | Yes |
| `eu.kalafatic.evocode.harness` | AgentEngine, OrchestrationEngine, ContextEngine, ToolEngine (registry + permissions + audit), CodingEngine, ExecutionEngine, change/diff management, review | `evo-code.core`, `evo-code.config`, `evo-code.repositories`, `evo-code.persistence` | Yes |
| `eu.kalafatic.evocode.java.tooling` | Java `LanguageToolProvider` using JDT Core (project model, AST, type resolution, references, hierarchies, diagnostics, refactorings, Maven/Tycho build, PDE/OSGi analysis) | `evo-code.core` (SPI), JDT, m2e-free Maven invocation | Yes (JDT Core only; refactorings headless subset) |
| `eu.kalafatic.evocode.server` | NanoHTTPD runtime: REST `/api/v1/*`, SSE event streams, cancellation, monitoring; headless `IApplication`; TEIP 1.1 server endpoints for family delegation | `evo-code.core/harness/persistence/config/repositories` | Yes (headless-only, no SWT) |
| `eu.kalafatic.evocode.ui` | RCP workbench: workspace explorer, editor, chat, sessions, diff viewer, review, git, console, build/test views, configuration | `evo-code.core/harness/...`, SWT/JFace, Workbench | No (RCP-only) |
| `eu.kalafatic.evocode.application` | Product `IApplication` for RCP mode (or stays in `evo-code.ui`), local-runtime bootstrap, remote-connect client | `evo-code.ui`/`evo-code.server` | split per mode |
| `eu.kalafatic.evocode.teip` | TEIP 1.1 client DTOs/client for EVO delegation + FHC 1.0 server surface consumed by TRYST via a future TRYST-side adapter (WP5.12; adapter code lives in TRYST per D5) | `evo-code.server` | Yes |
| `eu.kalafatic.evocode.tests` | Tycho surefire tests (domain, harness, repos, java tooling, persistence, server API, integration) | all | n/a |

### Application Lifecycle

The platform supports three access modes:

1. **Eclipse RCP**: Native desktop interface with SWT/JFace UI
2. **Web**: Independent browser interface with HTML/CSS/JS 
3. **Headless Server**: Application services without graphical dependencies

All modes share the same core application services and execution logic.

## Component Responsibilities

### Core Bundle (`eu.kalafatic.evocode.core`)
- Domain model, session/execution state machines, event model, lifecycle
- Service contracts and SPI interfaces
- Logging and port management
- Event bus implementation

### Config Bundle (`eu.kalafatic.evocode.config`) 
- LLM provider SPI and registry
- Model discovery and selection
- Credential vault (encrypted at rest)
- Git account management
- Role-based model routing

### Repositories Bundle (`eu.kalafatic.evocode.repositories`)
- Multi-repository workspace management
- JGit-based Git operations
- Repository access policies
- Cross-repo context handling

### Persistence Bundle (`eu.kalafatic.evocode.persistence`)
- SQLite database schema and migrations
- Session state persistence
- Filesystem artifact storage
- Retention and backup mechanisms

### Harness Bundle (`eu.kalafatic.evocode.harness`)
- Agent orchestration engine
- Context management engine  
- Tool execution engine
- Coding workflow execution
- Change/diff management
- Review and approval handling

### Java Tooling Bundle (`eu.kalafatic.evocode.java.tooling`)
- JDT/PDE-based Java development tools
- Project model, AST, type resolution
- References, hierarchies, diagnostics
- Refactorings and build operations
- Maven/Tycho integration

### Server Bundle (`eu.kalafatic.evocode.server`)
- NanoHTTPD web server implementation
- REST API `/api/v1/*` endpoints
- SSE event streaming
- Headless application entry point
- TEIP 1.1 server surface for family delegation

### UI Bundle (`eu.kalafatic.evocode.ui`)
- Eclipse RCP workbench interface
- Workspace explorer and editor
- Chat and session management
- Diff viewer and review tools
- Git operations and console
- Build/test execution views

## Technology Stack

- Java 21
- Eclipse RCP / Equinox OSGi 
- Maven / Tycho build system
- NanoHTTPD for web server
- JGit for Git operations
- SQLite for persistence
- Jackson for JSON processing
- SSE for streaming events

## Service Lifecycle and Dependencies

```
                     ┌──────────────────────────────────────────┐
                     │            eu.kalafatic.evocode            │
                     │  ui ──► application ◄── server ◄── web   │
                     │   │          │             │             │
                     │   ▼          ▼             ▼             │
                     │  harness ──► config ──► repositories     │
                     │   │          │             │             │
                     │   ▼          ▼             ▼             │
                     │  persistence ──► core ◄── java.tooling   │
                     └──────────────────────────────────────────┘
                                   (no EVO/TRYST/DStudio deps)
```

## Integration Contracts

### TEIP 1.1 Protocol
- Family protocol for execution delegation, status/events/result, capabilities, errors, auth, MCP tool plane
- EVO-Code implements a conformant TEIP 1.1 server surface (additive; no protocol change, no new endpoints)

### FHC 1.0 Contract
- Harness-level contract: adapter SPI + product-local registry + delegation semantics
- EVO-Code exposes an FHC execution surface through its HTTP API

## Port Conventions

EVO-Code uses the 58xxx range:
- HTTP 58080 (fallback range 58080–58580)
- Management 58380  
- Auxiliary 58680

## Key Features

### Session Model
- Unified session model across all clients
- Session lifecycle: CREATED → RUNNING → WAITING_FOR_APPROVAL → COMPLETED | FAILED | CANCELLED, plus SUSPENDED, ARCHIVED
- Concurrent modification guarded by single writer lock per session

### Multi-repository Support
- Workspace model with multi-repository support
- Cross-repo change collection and context
- Repository access policies (READ_ONLY/READ_WRITE)

### Inference Integration
- Provider SPI for LLM integration
- Support for multiple providers including Ollama
- Model discovery and selection
- Credential management

### Tool Execution
- Extensible tool registry
- Tool execution engine with permissions and audit
- JDT-based Java development tools
- Filesystem, Git, shell, build, test tools

### Web Interface
- Static web UI assets served by server bundle
- Dashboard, workspaces, sessions, chat, execution management
- Tool activity monitoring
- Diff review and change tracking

## Limitations and Notes

1. **No Spring/Node/Python/brokers**: The platform avoids external dependencies
2. **No duplicate implementations**: All access modes use the same core services
3. **Headless support**: Full functionality without SWT/Workbench dependencies
4. **OSGi service registration**: Manual registration via CoreActivator (no DS)
5. **SQLite persistence**: Local database for all state management

## Architecture Verification Status

Based on the existing implementation and tests, EVO-CODE demonstrates:

- ✅ Core initializes headless without SWT dependencies
- ✅ Server bundle starts with NanoHTTPD web server  
- ✅ All core bundles start in Equinox runtime
- ✅ REST API `/api/v1/*` endpoints available
- ✅ Web UI assets packaged and served
- ✅ SSE event streaming works
- ✅ Session lifecycle management functional
- ✅ Provider configuration and model discovery working

The platform is ready for further validation of integration points with ENR and TRYST.