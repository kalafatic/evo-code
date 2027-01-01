# EVO-Code Desktop Automation — Architecture Discovery (Phase 0)

Date: 2026-12-28  
Repository: `/home/petr/git/evo-code-221126`  
Mode: discovery / architecture analysis before implementation (no production source changes made for
desktop automation yet).

## 1. Existing EVO-Code architecture (inspected)

### 1.1 Execution, tools, permissions, persistence

| Area | Existing implementation | Reuse decision |
|---|---|---|
| Session execution | `eu.kalafatic.evocode.harness.execution.SessionExecutor` — asynchronous execution, cancellation, timeouts, rework/evaluation, recovery, `blockedTools` policy, service-map construction for the agent loop | Reuse unchanged; desktop tools run in this loop. Optionally inject existing `AttachmentService` into its per-run services for screenshot image delivery. |
| Tool contract | `eu.kalafatic.evocode.harness.tool.Tool` (`definition()`, `execute(ToolContext, Map)`, `supportsCancellation()`, `supportsReadOnlyExecution()`, `cancel()`), `ToolDefinition(name, description, parametersJson, readOnly, scope)`, `ToolResult(success, output, error)` | Reuse; add desktop tools as ordinary `Tool` implementations. No second ToolEngine. Optional backward-compatible image attachment metadata on `ToolResult` for screenshots. |
| Tool dispatch | `ToolEngine` — single execution authority; read-only role gate (`readOnly` roles cannot call mutating tools unless `supportsReadOnlyExecution`), RUNNING-session gate for mutating tools, `ToolCall` audit records, `TOOL_CALL_STARTED/COMPLETED` events on `EventBus`, cancellation via `cancel(sessionId)` | Reuse; desktop tools go through `ToolEngine.execute` and are audited automatically. Do not bypass with direct OS access outside tools. |
| Tool registration | `HarnessActivator` creates `DefaultToolRegistry`, registers built-in tools (`read_file`, `write_file`, `edit_file`, `list_files`, `search_code`, `shell`, `build`, `tests`, git tools, `delegate_task`, `engineering_workflow`), optional `RemoteEclipseToolProvider` tools | Register desktop tools here. Desktop service registered as OSGi service for server/UI access; one shared instance. |
| Existing permissions / approval | `ToolEngine` read-only-role and RUNNING-state checks; `SessionExecutor.setBlockedTools`/agent-loop `blockedTools` blocks tools until approval; session/review `ReviewService` approval for change sets; `EvoCodeApi` accepts `blockedTools` on session start; `SessionState.WAITING_FOR_APPROVAL` | Reuse: split read-only inspection tool, reversible interaction tool, and persistent/destructive commit tool; `desktop_commit` can be included in existing `blockedTools` until user approval; explicit confirmation argument for destructive operations. Do not create a second permission store. |
| Process execution/sandbox | `ExecutionService` + `ProcessSandbox`/`SandboxLauncher` — single process authority; Landlock OS isolation via Java 25 FFM (`java.lang.foreign`); environment sanitization; bounded output; cancellation | Keep for shell/build/test. Desktop input/window/AT-SPI native calls are not `ExecutionService` child processes; they use a dedicated optional desktop backend abstraction with bounded timeouts/cancellation. FFM native-access precedent already exists in `SandboxLauncher`. |
| Persistence | SQLite services (`SqliteSessionService`, `SqliteAttachmentService`, etc.), existing `sessions` metadata JSON, `attachments` table/content-addressed files | Reuse session id and `AttachmentService` for durable screenshot/image artifacts; keep desktop session interaction state in memory (element refs/context) keyed by existing session id; no independent session manager/persistence layer. |
| Events | single `EventBus` + `EvoCodeEventType` + `StandardEvent` | Publish desktop operation events/diagnostics via existing `EventBus` (new event types if needed); no parallel event bus. |
| Configuration | `CoreConfiguration`/`ConfigurationService` + `EvoCodeConfigurationService` JSON (`<dataDir>/evo-code/config/evo-code-config.json`) with defaults, validation, profiles; system properties/env conventions | Add a `desktop` configuration section with defaults/validation in existing configuration JSON plus optional system-property/env overrides for tests/deployments. No machine-specific harevo-coded paths. |
| Providers / multimodal | `ChatMessage` supports `images` (base64 data URLs); `OpenAiCompatibleProvider` serializes `image_url`; `OllamaProvider` serializes `images`; `ModelDefinition.capabilities` parses Ollama per-model capabilities including `vision` | Reuse for screenshots. Screenshot tool stores PNG via `AttachmentService`; agent loop only attaches image to a provider message when the selected model declares `vision`; otherwise returns an explicit limitation and relies on semantic accessibility/coordinates. |
| Server/API | `EvoCodeHttpServer`/`EvoCodeApi` — existing `/api/v1/tools` list and `/api/v1/tools/{name}/execute` dispatch through `ToolEngine`; SSE events; `EvoCodeApiClient` in `client` plugin | Desktop tools become available automatically via `/api/v1/tools` and `/execute`. Add small read-only `/api/v1/desktop/status` + `/api/v1/desktop/screenshot` endpoints backed by the same `DesktopAutomationService` for WYSIWYG views. |
| RCP UI | `eu.kalafatic.evocode.ui` perspective `EVO-Code` with `Workspace Explorer`, `Console`, and registered views (`Activity`, `Changes`, `Port & Network Monitor`, etc.) | Add `Desktop Automation` view using HTTP API through existing `RuntimeConnection`/`EvoCodeApiClient`; no separate automation UI. |
| Web UI | `plugins/eu.kalafatic.evocode.server/web` SPA with existing pages and JS modules; `tooling.js` executes tools via `/api/v1/tools/{tool}/execute` | Add an integrated desktop view/page using existing shell/CSS/API conventions and same backend endpoints. |
| Browser capabilities | Only SWT `Browser`/UI embedding and browser opening (`DesktopActions`, `EvoCodeMultiPageEditor`); no Playwright/Selenium/web automation tool or service exists | Do not duplicate a browser framework. Generic desktop tools operate on browser windows as desktop applications (AT-SPI where exposed, visual fallback otherwise); browser-specific automation remains a future extension. |
| Existing screenshot/computer capability | No production screenshot/computer-use/AT-SPI/window/input tool exists. `EvoCodeConfigurationPanel` has a standalone SWT screenshot harness for tests; `InputComposer` supports pasted images as attachments | Implement desktop capability fresh in harness (no duplicate existing implementation to reuse). |

### 1.2 Tool conventions and schemas

- Tool names use snake_case (`read_file`, `engineering_workflow`); arguments are JSON objects with
  JSON-schema strings in `ToolDefinition.parametersJson`; `ToolArgumentRepair` applies bounded repair
  before execution; results are JSON strings wrapped by `ToolEngine` in `ToolResult`.
- Long-running tools support cancellation via `Tool.supportsCancellation()` and `cancel()`; bounded
  timeouts are expected.
- Existing read-only agent roles (`TESTER`, `REVIEWER`, `ARCHITECT`) block mutating tools; desktop
  inspection (`readOnly=true`) remains available to read-only roles, while desktop input must respect
  those gates.

## 2. Actual environment probe (this machine, discovery only)

Commands/probes used (no source changes):

- `ps` / `/proc/<pid>/environ`: Eclipse RCP IDE PID 938734 (`org.eclipse.epp.package.rcp.product`),
  Java 25, `DISPLAY=:1`, `XDG_SESSION_TYPE=x11`, `XDG_CURRENT_DESKTOP=ubuntu:GNOME`,
  `GTK_MODULES=gail:atk-bridge`.
- X11: `/tmp/.X11-unix/X1` exists; X11 desktop has 4 workspaces; Eclipse main window was on desktop 2
  (`_NET_WM_DESKTOP=2`), title `eclipse-workspace-evo-1226 - ... - Eclipse IDE `, geometry
  1884x1011 (+36+69); `xwininfo`, `xprop` available.
- Screenshot/input probe (Java 25 `java.awt.Robot`): `GraphicsEnvironment.isHeadless()==false`,
  one screen `1920x1080` at scale `1.0x1.0`, virtual bounds `(0,0,1920,1080)`;
  `Robot.createScreenCapture` took ~58 ms and produced a 293 KB PNG.
- Accessibility probe (Java 25 FFM against system `libatspi.so.0`, `libgobject-2.0.so.0`,
  `libglib-2.0.so.0`): `atspi_get_desktop(0)` returned 21 applications, including Eclipse pid 938734;
  role/name/process-id/child traversal worked; Eclipse frame accessible children include menus and
  preference dialog controls (demonstrated during prior manual inspection of Preferences → General).
  Accessibility bus (`org.a11y.Bus`) present; GTK accessibility bridge loaded in Eclipse.
- Native libraries/Tools present here: `libX11.so.6`, `libXtst.so.6`, `libatspi.so.0`,
  `libgobject-2.0.so.0`, `libglib-2.0.so.0`, `xwininfo`, `xprop`, `xwd`, `ffmpeg`, `gdbus`,
  `busctl`; absent: `xdotool`, `wmctrl`, `import`, `gnome-screenshot`, `scrot`; Java 25 is the
  production runtime. Python GI/Atspi is available on this machine for manual probes only (not used
  in production).
- EVO-Studio source target (`/home/petr/git/evo-studio-221126`): product `eu.kalafatic.dstudio.product`
  materialized at `product/eu.kalafatic.dstudio.product/target/products/eu.kalafatic.dstudio.product.id/linux/gtk/x86_64/evostudio`.
  Inspection of `plugins/eu.kalafatic.dstudio.application/.../ApplicationActionBarAdvisor.java`
  shows standard File/Edit/Navigate/Search/Models/Harness/Tools/Window/Help menus; source tree has
  no `org.eclipse.ui.preferencePages` extension. "Models" is a top-level menu with `Show Inference
  View` / `Refresh Models`, and model selection/config dialogs are in EVO-Studio UI views/editors
  (`InferenceView`, `InferenceWorkspaceView`, `ModelManagerView`, `InferenceEngineConfigDialog`,
  `RunHarnessDialog`). The runtime Preferences dialog therefore contains Eclipse platform
  preference pages (General, etc.) rather than a `Models` preference page in the current source;
  acceptance tests must verify actual runtime behavior and report this explicitly rather than
  inventing a page.

## 3. Gap analysis

Missing capabilities to implement natively in EVO-Code:

1. Desktop capability detection (OS/display server/DE/session/monitors/scale/permissions/backends).
2. Window discovery/activation/state management with stable ids and multi-window identification.
3. Screenshot acquisition (full desktop/window/region, multi-monitor, scaling, bounded image).
4. Native input control (mouse/keyboard/drag/scroll/text/clipboard) and post-action observation.
5. Optional AT-SPI accessibility provider (tree, semantic search, properties/values/states/actions,
   element references with stale detection and invalidation).
6. Cohesive `DesktopAutomationService` with per-EVO-Code-session interaction contexts, locking,
   cancellation, bounded timeouts, element ref lifecycle, risk/confirmation classification.
7. Desktop tools in existing `ToolEngine` and multimodal screenshot delivery to vision-capable models.
8. Optional honest Wayland support via detected utilities/protocol capabilities (no fake universal
   Wayland support).
9. WYSIWYG integration in existing RCP UI and web UI; configuration; documentation; tests.

## 4. Architecture decisions for Phase 1+

- **Single capability service** `eu.kalafatic.evocode.harness.desktop.DesktopAutomationService`
  registered in OSGi by `HarnessActivator`, shared by tools, server API, and UI (through HTTP API).
- **Backend abstraction**:
  - `X11DesktopBackend`: Java 25 `java.awt.Robot` for screenshot/input + Java 25 FFM (`libX11`,
    `libXtst`) for EWMH/X11 window discovery/management. No external `xdotool`/`wmctrl` dependency.
  - `WaylandDesktopBackend` (optional, honest): detects Wayland; uses detected optional utilities
    (`grim` screenshot, `wtype`/`ydotool` input, `wl-copy` clipboard) where present; otherwise reports
    unsupported capability. Window management is limited/unsupported unless a supported compositor
    protocol/tool is detected; never claims full Wayland support.
  - `UnavailableDesktopBackend`: explicit capabilities with reasons (headless/no DISPLAY/disabled).
- **Accessibility provider** `AtspiAccessibilityProvider`: Java 25 FFM loading `libatspi.so.0`,
  `libgobject-2.0.so.0`, `libglib-2.0.so.0`; optional probe; bounded tree and semantic operations;
  locator + snapshot element refs scoped to existing EVO-Code session; stale/missing detection; no
  Python runtime. If library/bus unavailable, reports `accessibilityAvailable=false` with reason and
  falls back to visual interaction only when explicitly appropriate.
- **Tools** (names final; generic operations, not per widget):
  - `desktop_inspect` (read-only): capabilities, displays, windows, active window, find application,
    application windows, screenshot, accessibility tree, find element, element properties/value,
    wait for window/dialog.
  - `desktop_interact` (reversible interactions, non-read-only): activate/restore/minimize/maximize
    windows, focus/select/toggle/expand/collapse semantic elements, scroll, click/double/right click,
    move, drag, type text, press key/hotkey, clipboard read/write, wait; reports strategy
    (`semantic`/`visual_coordinate`) and verification state; refuses persistent/destructive risk.
  - `desktop_commit` (persistent/destructive operations, non-read-only, approval-aware): explicit
    save/apply/close/confirm clicks/keys with `confirm=true`; usable with existing `blockedTools`
    approval policy; semantic-first, visual fallback requires explicit confirmation risk.
- **Multimodal screenshot delivery**: screenshot stored in `AttachmentService`; `ToolResult` carries
  bounded attachment reference; `ToolCallingAgentLoop` resolves and attaches image data URL to next
  model message only when selected model `capabilities` contains `vision`; otherwise explicit
  `visionDelivered=false` limitation and agent uses semantic tree/coordinates.
- **No new runtime/session/orchestration**: all operations flow through `ToolEngine`/existing
  `SessionExecutor` service map and existing session IDs.

