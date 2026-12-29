# EVO-Code Desktop Automation — Implementation Plan

Date: 2026-12-28  
Discovery: `DESKTOP_AUTOMATION_ARCHITECTURE_DISCOVERY.md`

## Phase 1 — Core desktop capability
- `eu.kalafatic.evocode.harness.desktop` package:
  - `DesktopEnvironment`: capability discovery (OS, X11/Wayland, DE, session, AWT headless,
    display/monitors/scaling, available native libs/utilities, permissions, distinct availability
    flags and explicit limitation reasons).
  - `DesktopBackend` interface + `X11DesktopBackend` (AWT Robot + Java 25 FFM libX11/libXtst EWMH
    window management), `WaylandDesktopBackend` (honest optional utility-backed subset),
    `UnavailableDesktopBackend`.
  - `DesktopAutomationConfig` read from existing EVO-Code configuration JSON section `desktop`
    (defaults + validation) with system-property/env overrides for diagnostics/tests.
  - `DesktopAutomationService`: shared capability, per-session context/locking, bounded timeouts,
    cancellation, window/application resolution, screenshot capture/attachment storage, input
    dispatch, operation result strategy/verification fields, cleanup.
- Register `desktop_inspect`, `desktop_interact`, `desktop_commit` tools in `HarnessActivator`
  through existing `DefaultToolRegistry`/`ToolEngine`. Register `DesktopAutomationService` as an
  OSGi service. No new runtime/session manager.

## Phase 2 — Accessibility integration
- `AtspiAccessibilityProvider` using Java 25 FFM with optional runtime loading:
  - application/window/root discovery; bounded tree retrieval with roles/names/descriptions/states/
    values/actions/bounds/parent-child; semantic search with filters; element properties/value;
    focus/activate/set value/select/toggle/expand/collapse/scroll operations;
  - per-session element references (`el-*`) resolved by locator + snapshot identity; stale/missing
    detection; invalidation on window change/context reset/TTL; resource cleanup.
- If AT-SPI unavailable: report reason; no invented names/values; allow visual strategy only with
  explicit limitation.

## Phase 3 — Eclipse RCP / SWT support
- Use generic AT-SPI adapter for Eclipse SWT/JFace (verified sufficient for Preferences dialog
  menus/tree/checkboxes/radio buttons/text fields/buttons). No invasive in-process bridge unless a
  demonstrated SWT/JFace capability gap requires it; document actual findings.
- Add application metadata matching (window pid/title/class/role) and window selection for multiple
  windows/dialogs of same application.

## Phase 4 — Agent integration
- Tools through existing `ToolEngine`; update `ToolCallingAgentLoop` to deliver screenshot
  attachments to vision-capable models via existing `ChatMessage.images` and report non-vision
  limitation otherwise; preserve existing tool argument repair/audit/events.
- Risk classification/confirmation: read-only inspect; reversible interact; persistent/destructive
  commit with `confirm=true` and existing `blockedTools` approval integration; never auto-confirm
  destructive actions; redact sensitive typed text from audit/messages.
- Session lifecycle integration: per-session desktop context keyed by existing session id; operation
  lock; cancellation/timeout; window/display changes/application termination detected and reported.
- Documentation for agent workflow/verification behavior in tool descriptions/system prompt guidance.

## Phase 5 — WYSIWYG integration
- Server: read-only `/api/v1/desktop/status` and `/api/v1/desktop/screenshot` endpoints using the
  shared `DesktopAutomationService`; expose same via existing client.
- RCP: `Desktop Automation` view registered in `ui/plugin.xml` + perspective shortcut/menu; shows
  active desktop/backend, displays, windows, active/selected window, screenshot preview, bounded
  accessibility tree, element properties, last action/strategy/verification/error; refresh action.
- Web: integrated `desktop.html` page (or panel) using existing shell/CSS/API conventions and nav
  entry; same backend endpoints; no separate automation application.

## Phase 6 — Testing and acceptance
- Unit/integration tests: capability detection matrices (X11/Wayland/headless/unavailable
  permissions/backends), config parsing, window selection/multi-window, screenshot bounds/scaling,
  semantic search/operations, stale refs, risk/confirmation, locking/cancellation/timeouts, tool
  dispatch/read-only/blockedTools, screenshot vision delivery/non-vision limitation, sensitive text
  redaction, server endpoints.
- Real desktop tests (gated/executed with DISPLAY): real X11 desktop discovery/screenshot/input,
  AT-SPI tree against real application, SWT/RCP Preferences inspect (no modification), isolated
  SWT/RCP setting change + save + reopen persistence, unexpected dialog, multiple windows, generic
  Linux application, failure/recovery (closed app, stale element, timeout, cancellation), latency
  measurements.
- EVO-Studio real application test: launch/inspect actual materialized product with isolated
  workspace/home; verify actual Preferences pages and honestly report absence/presence of Models
  preference page; test model/config UI where actual; do not modify user's production data.
- EVO-Code interface tests: headless HTTP tool/agent execution, web UI endpoint, RCP view/class/build;
  full regression `mvn -B verify`.
- Deliver final evidence-based report with test table, screenshots, accessibility tree examples,
  latency measurements, limitations, and precise status classifications.
