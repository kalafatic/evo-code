# EVO-Code Desktop Automation — Implementation and Acceptance Report

Date: 2026-12-28  
Repository: `/home/petr/git/evo-code-221126`  
Runtime standard: Java 25 (`25.0.5.1` on the acceptance machine), Eclipse RCP/Equinox/OSGi/Tycho, SWT, EMF, existing EVO-Code architecture.  
Evidence root: `/tmp/evo-llm-benchmark/desktop-automation/evidence/` (working copy under `/tmp/opencode/evo-desktop-live/evidence/`).

## 1. Executive summary

Desktop automation and semantic GUI interaction is implemented as a native capability of the existing EVO-Code harness, not as a second runtime or automation service:

- One shared `eu.kalafatic.evocode.harness.desktop.DesktopAutomationService`, registered as an OSGi service in `HarnessActivator`, is used by agent tools, server APIs, the RCP view and the web view.
- Three existing-ToolEngine tools separate inspection, reversible interaction and persistent/destructive commit:
  - `desktop_inspect` (read-only)
  - `desktop_interact` (reversible, non-read-only)
  - `desktop_commit` (persistent/destructive, requires `confirm=true`, compatible with existing `blockedTools` approval policy)
- Semantic AT-SPI interaction is implemented with Java 25 FFM against system `libatspi.so.0`, `libgobject-2.0.so.0` and `libglib-2.0.so.0`. No Python production runtime, Node.js, Spring or second browser framework was introduced.
- X11 screenshot/input uses JDK AWT `Robot`; X11 window management uses Java 25 FFM against `libX11.so.6` (EWMH), without requiring `xdotool` or `wmctrl`.
- Wayland is implemented only as an explicitly detected optional-tool subset (`grim`, `wtype`, `wl-copy`, `wl-paste`); unsupported window management and pointer input are reported honestly.
- The WYSIWYG surface is integrated into the existing server API/client, RCP workbench view (`Desktop Automation`) and web navigation page (`desktop.html`), all read-only observers of the shared service.
- Real EVO-Studio RCP/SWT acceptance was executed against the materialized EVO-Studio product with an isolated `user.home` and workspace. It passed RCP-01 through RCP-04, including an isolated preference change, save/reopen persistence check and restoration.
- Real headless EVO-Code product HTTP tool execution against real EVO-Studio passed deterministically (semantic window discovery, Preferences page selection, tree inspection, screenshot, semantic Cancel).

The two issues found during acceptance were corrected:

1. Default accessibility search depth was too shallow for Eclipse/SWT Preferences page cells (depth 13); bounded default depth/search was raised to 20.
2. `OllamaProvider` sent data-URL images to Ollama `/api/chat`, which expects raw base64 (`HTTP 400: illegal base64 data at input byte 4`); provider-neutral data URLs are now converted to raw base64 for Ollama only.

An independent read-only review was also reconciled against actual source. Reported findings claiming SWT in harness/core and direct shell command execution did not exist in the implementation (SWT is confined to the UI bundle; no shell execution path exists in `DesktopAutomationService`). Valid hardening suggestions were applied: word-based persistent/destructive name classification, positive region dimension validation, tolerant boolean argument parsing, default depth fixes and web session-key alignment.

## 2. Technical rationale and architecture

### 2.1 Existing architecture reused

- Existing `ToolEngine`, `DefaultToolRegistry`, `ToolCallingAgentLoop`, `SessionExecutor`, `MultiAgentRuntime`, `InMemorySessionService`, `AttachmentService`, `EventBus`, `RuntimeManager`, provider abstractions, configuration service and server/client/RCP/web shell are reused.
- No second agent loop, tool registry, session manager, event bus, browser framework, Spring context, Node.js or Python runtime was created.
- Per-session desktop state is keyed by the existing EVO-Code session id. Element references (`el-N`) are session-scoped, bounded and invalidated on window activation/context reset/30-minute idle TTL; stale/disposed references fail explicitly with `STALE_ELEMENT_REFERENCE`.
- Desktop operations are serialized per session with timeout/cancellation reporting (`OPERATION_TIMEOUT`, `CANCELLED`).

### 2.2 Strategies and honesty

- Built-in strategy order is `semantic`, `application_adapter`, then `visual_coordinate`.
- Semantic AT-SPI results report `strategy=semantic` with verification states such as `verified`, `action_dispatched`, `value_redacted`, `unconfirmed`, `value_mismatch`.
- Coordinate/pointer/keyboard input reports `strategy=visual_coordinate` or `keyboard_input`; coordinate actions are reported as `unverified` unless a screenshot verification is explicitly requested. The implementation never claims semantic success for coordinate input.
- Missing AT-SPI, missing optional Wayland utilities, headless sessions and blocked applications return explicit limitation/error reasons instead of fabricated capabilities.

### 2.3 Risk separation and approval

- Read-only inspection is confined to `desktop_inspect`.
- Reversible interaction is confined to `desktop_interact`. It refuses `desktop_commit`-only persistent/destructive activation by checking element names with word-based classification (`Save`, `Apply`, `Delete`, `OK`, `Close`, etc.) and refuses non-reversible risk values.
- Persistent/destructive actions go through `desktop_commit`, which requires `confirm=true`, supports `risk=persistent|destructive`, refuses destructive coordinate clicks without a semantic ref unless `allowVisualDestructive=true` is explicitly configured, and remains compatible with the existing session `blockedTools` approval policy.
- Close is a polite close request; if the window remains present, the result reports `confirmationDialogPossible=true` instead of claiming success or force-killing.
- Sensitive text arguments (`sensitive=true`) are redacted from ToolEngine audit/event argument JSON and from tool results; password-role accessibility values are redacted automatically.

### 2.4 Configuration

The existing EVO-Code configuration JSON now has a `desktop` section:

```json
{
  "enabled": true,
  "backend": "auto",
  "accessibilityEnabled": true,
  "screenshotMaxWidth": 1600,
  "screenshotMaxHeight": 1200,
  "operationTimeoutMs": 15000,
  "verificationPolicy": "semantic_then_visual",
  "allowedApplications": [],
  "allowVisualDestructive": false
}
```

Property/environment overrides use existing diagnostic conventions: `evo-code.desktop.*` and `EVO_CODE_DESKTOP_*`. Invalid values are validated/clamped by `EvoCodeConfigurationService` and `DesktopAutomationConfig`.

## 3. Dependencies and licenses

No new Maven/Tycho dependency or bundled native library was added.

| Dependency | Use | License / availability |
|---|---|---|
| JDK 25 `java.awt.Robot`, `javax.imageio`, FFM API | X11 screenshot, input, FFM linkage | JDK standard runtime |
| System `libX11.so.6` | X11 window discovery/EWMH window management via FFM | System MIT-licensed X11 library, dynamically loaded |
| System `libatspi.so.0` | Accessibility tree/search/actions/selection via FFM | System LGPL-2.1 AT-SPI library, dynamically loaded |
| System `libgobject-2.0.so.0`, `libglib-2.0.so.0` | AT-SPI object lifetime/error handling via FFM | System LGPL-2.1 GLib/GObject, dynamically loaded |
| Existing Jackson jars in harness bundle | Desktop JSON/config serialization | Existing project dependency |
| Optional Wayland utilities `grim`, `wtype`, `wl-copy`, `wl-paste` | Optional Wayland screenshot/input/clipboard subset | Dynamically detected; not required, installed or bundled |

No Python or Node.js runtime is required or used by production code. Python was used only for out-of-tree acceptance orchestration under `/tmp/opencode`.

## 4. Implemented components

### 4.1 Harness desktop package

- `DesktopModels.java`: capabilities, displays, windows, elements, results and error codes.
- `DesktopAutomationConfig.java`: configuration defaults/validation and JSON/property/env loading.
- `DesktopEnvironment.java`: OS/session/display/DE/library/utility detection with injectable test facts.
- `DesktopBackend.java`: backend contract.
- `X11DesktopBackend.java`: AWT Robot screenshot/input and FFM libX11 EWMH window discovery/activation/minimize/maximize/restore/move-resize/polite-close.
- `WaylandDesktopBackend.java`: honest optional-utility subset with explicit unsupported operations.
- `UnavailableDesktopBackend.java`: explicit unavailable state.
- `AtspiAccessibilityProvider.java`: FFM AT-SPI application/window scope resolution, bounded tree, semantic search, properties/values, focus, action invocation, set value, selection (including Eclipse table/tree selection), toggle, expand/collapse; locator/snapshot validation; password redaction.
- `DesktopAutomationService.java`: shared capability, capability reporting, per-session lock/contexts/refs, windows, applications, screenshots (scaled, bounded, attachment-backed), accessibility tree/search/operations, waits, input, allowed-application checks, risk/redaction and status snapshot.

### 4.2 Tools and agent integration

- `DesktopToolSupport.java`, `DesktopInspectTool.java`, `DesktopInteractTool.java`, `DesktopCommitTool.java`.
- Registered in `HarnessActivator`; `DesktopAutomationService` is registered as an OSGi service.
- `ToolResult` supports optional `imageAttachments` while preserving the existing constructor; `Tool` supports audit argument redaction; `ToolEngine` applies redaction to recorded calls/events.
- `ToolCallingAgentLoop` delivers screenshot attachments through existing `ChatMessage.images` to vision-capable models and reports an explicit limitation for non-vision models. Session/MultiAgent attachment-service suppliers were wired through `HarnessActivator`, `SessionExecutor` and `MultiAgentRuntime`.
- `blockedTools` diagnostics were made desktop-aware while preserving existing file-edit proposal behavior.
- `OllamaProvider` strips data-URL prefixes for Ollama's raw-base64 `images` contract while OpenAI-compatible providers keep data-URL format.

### 4.3 WYSIWYG integration

- Server `EvoCodeApi` read-only endpoints: `/api/v1/desktop/status`, `/capabilities`, `/screenshot`, `/tree`; desktop error-code mapping to HTTP status codes.
- `ServerActivator` injects the shared desktop service; `EvoCodeApiClient` exposes `desktopStatus`, `desktopScreenshot`, `desktopTree`.
- RCP `DesktopAutomationView` registered in `ui/plugin.xml`, perspective shortcut and Navigate menu; displays capabilities/windows/screenshot preview/tree/last strategy/verification/error. It executes no desktop actions itself.
- Web `desktop.html` + `js/desktop.js` with navigation link in `index.html`; uses the existing active chat session record `evo-code.chat.session.v1`.

## 5. Files added and modified

### Added

- `DESKTOP_AUTOMATION_ARCHITECTURE_DISCOVERY.md`
- `DESKTOP_AUTOMATION_IMPLEMENTATION_PLAN.md`
- `DESKTOP_AUTOMATION_IMPLEMENTATION_REPORT.md`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/desktop/`
  - `DesktopModels.java`, `DesktopAutomationConfig.java`, `DesktopEnvironment.java`,
    `DesktopBackend.java`, `X11DesktopBackend.java`, `WaylandDesktopBackend.java`,
    `UnavailableDesktopBackend.java`, `AtspiAccessibilityProvider.java`,
    `DesktopAutomationService.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tools/`
  - `DesktopToolSupport.java`, `DesktopInspectTool.java`, `DesktopInteractTool.java`,
    `DesktopCommitTool.java`
- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/views/DesktopAutomationView.java`
- `plugins/eu.kalafatic.evocode.server/web/desktop.html`
- `plugins/eu.kalafatic.evocode.server/web/js/desktop.js`
- `tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/desktop/`
  - `DesktopAutomationUnitTest.java`, `DesktopVisionDeliveryTest.java`,
    `DesktopAgentLoopIntegrationTest.java`, `DesktopLiveIntegrationTest.java`,
    `DesktopEvoStudioLiveTest.java`, `DesktopServerApiTest.java`

### Modified (desktop-related)

- `plugins/eu.kalafatic.evocode.harness/META-INF/MANIFEST.MF` (desktop package export)
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tool/ToolResult.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tool/Tool.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/tool/ToolEngine.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/orchestration/ToolCallingAgentLoop.java`
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/execution/SessionExecutor.java` (attachment-service wiring)
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/agent/MultiAgentRuntime.java` (attachment-service wiring)
- `plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/internal/HarnessActivator.java` (service/tools/wiring)
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/system/EvoCodeConfigurationService.java`
- `plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/OllamaProvider.java` (Ollama image payload conversion)
- `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeApi.java` (desktop endpoints/error mapping)
- `plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/internal/ServerActivator.java` (service injection)
- `plugins/eu.kalafatic.evocode.server/web/index.html` (Desktop navigation link)
- `plugins/eu.kalafatic.evocode.client/src/eu/kalafatic/evocode/client/EvoCodeApiClient.java`
- `plugins/eu.kalafatic.evocode.ui/plugin.xml`
- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/EvoCodePerspectiveFactory.java`
- `plugins/eu.kalafatic.evocode.ui/src/eu/kalafatic/evocode/ui/EvoCodeActionBarAdvisor.java`
- `tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/server/FrontendDeliveryTest.java`
- `tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/rcp/RcpWorkbenchSmokeTest.java`
- `tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/config/OllamaProviderTest.java`

Pre-existing unrelated uncommitted Phase 4/5 and UI/distribution changes were preserved.

## 6. Verification results

### 6.1 Full build

Command executed with Java 25 and Maven wrapper 3.9.12:

```sh
DISPLAY=:1 XAUTHORITY=/run/user/1000/gdm/Xauthority \
DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus \
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 \
PATH=/usr/lib/jvm/java-25-openjdk-amd64/bin:$PATH \
~/.m2/wrapper/dists/apache-maven-3.9.12/6068d197/bin/mvn -B verify
```

Result: **BUILD SUCCESS** — `Tests run: 507, Failures: 0, Errors: 0, Skipped: 6`.

The 6 skipped tests are environment-gated live tests: 3 `DesktopLiveIntegrationTest` cases (require `EVO_CODE_DESKTOP_LIVE_TEST=1`), `EnrLiveIntegrationTest`, `DeepSeekLiveSmokeTest`, and `LiveOllamaTest`. They were executed separately where applicable below.

### 6.2 Test table

| ID | Scope / Test | Environment | Result | Evidence |
|---|---|---|---|---|
| UNIT-01 | `DesktopAutomationUnitTest` — capability honesty, Wayland limitations, multi-window/ambiguity, scaling/attachment, session lock timeout/cancel, allowed apps, read-only roles/redaction/confirmations/strategy honesty, stale refs, persistent-name classification | In-memory fake backend, no display | **8/8 PASS** | `targeted-fixes-test.log`, `full-mvn-verify.log` |
| UNIT-02 | `DesktopVisionDeliveryTest` — vision model receives image data URL; non-vision receives explicit limitation | In-memory provider script | **2/2 PASS** | `full-mvn-verify.log` |
| INT-01 | `DesktopAgentLoopIntegrationTest` — agent observe/interact/failure recovery, honest `visual_coordinate`/`unverified`, `blockedTools` prevents `desktop_commit` from reaching backend, read-only inspection still works | Fake backend through real `ToolEngine`/`ToolCallingAgentLoop` | **3/3 PASS** | `agent-loop-integration-test.log`, `full-mvn-verify.log` |
| INT-02 | `DesktopServerApiTest` — real HTTP `/api/v1/desktop/capabilities|status|screenshot|tree` and `/api/v1/tools/desktop_inspect/execute`; precise 503 when AT-SPI disabled | Embedded HTTP server + fake backend | **1/1 PASS** | `server-api-test.log`, `full-mvn-verify.log` |
| INT-03 | `FrontendDeliveryTest` — desktop page/script delivered, nav link present, JS consumes read-only endpoints and existing active-session key | Bundle delivery test | **9/9 PASS** (includes desktop assertions) | `frontend-delivery-test.log`, `full-mvn-verify.log` |
| INT-04 | `RcpWorkbenchSmokeTest` — real EVO-Code SWT workbench starts, `Desktop Automation` view is registered and instantiated | Real SWT/RCP workbench, X11 `DISPLAY=:1` | **1/1 PASS** | `rcp-workbench-smoke-test.log`, `full-mvn-verify.log` |
| INT-05 | `OllamaProviderTest` — image data URL converted to raw base64 for Ollama `/api/chat`; raw base64 preserved | Mock HTTP server | **13/13 PASS** (updated image test) | `targeted-fixes-test.log`, `full-mvn-verify.log` |
| LIVE-01 | `DesktopLiveIntegrationTest.realDesktopDiscoveryScreenshotAndWindows` — real X11 capabilities, display, real window list, 640×360 screenshot attachment | Real X11 `:1`, real desktop | **PASS** | `generic-desktop-live-test.log`, `live-final-all.log` |
| LIVE-02 | `DesktopLiveIntegrationTest.genericGtkApplicationSemanticInspectionInputVerificationAndRecovery` — real zenity GTK/AT-SPI tree, semantic set value, keyboard hotkey/type/press, coordinate click honesty, screenshot, stale ref after close, timeout/cancel recovery | Real X11 + AT-SPI + zenity | **PASS** | `generic-desktop-live-test.log`, `live-final-all.log` |
| LIVE-03 | `DesktopLiveIntegrationTest.realWindowManagementActivateMoveMinimizeRestoreAndPoliteClose` — real mousepad window activate/move-resize/minimize/restore/polite close | Real X11 EWMH WM + mousepad | **PASS** | `generic-desktop-live-test.log`, `live-final-all.log` |
| RCP-01 | `DesktopEvoStudioLiveTest` — inspect actual EVO-Studio Preferences/General controls without modification; close via Cancel; document page inventory and absent `Models` preference page | Real materialized EVO-Studio product, isolated home/workspace | **PASS** | `rcp-evo-studio-test.log`, `live-final-all.log`, `evo-studio-preferences-evidence.json` |
| RCP-02 | `DesktopEvoStudioLiveTest` — isolated setting change (`Show heap status`), pending read-back, explicit `desktop_commit` with `confirm=true` (`Apply and Close`), reopen persistence, restore original and verify | Real EVO-Studio, isolated configuration | **PASS** | `rcp-evo-studio-test.log`, `live-final-all.log` |
| RCP-03 | `DesktopEvoStudioLiveTest` — unexpected dialog (`Reset Perspective`), inspect buttons/tree, safe close via `No`, return to main window | Real EVO-Studio | **PASS** | `rcp-evo-studio-test.log`, `live-final-all.log` |
| RCP-04 | `DesktopEvoStudioLiveTest` — multiple EVO-Studio windows (`Open in New Window`), distinct stable window ids, activate/maximize target, close target politely, original window untouched | Real EVO-Studio | **PASS** | `rcp-evo-studio-test.log`, `live-final-all.log` |
| HTTP-01 | Deterministic headless EVO-Code product + real EVO-Studio tool API (`/api/v1/tools/*`): wait/find app, activate window, find/activate Preferences menu, wait Preferences, find `General` with default depth, select page, get tree with default bounds, capture screenshot, verify controls/values, semantic Cancel, verify closed | Built headless EVO-Code product + real EVO-Studio, isolated config | **PASS** | `headless-product-http-tools.json`, `headless-product-http-tools-run.log` |
| AGENT-01 | Real headless EVO-Code agent + local Qwen3.8 model (`qwen3.8-bench-32k:latest`): locate EVO-Studio via `desktop_inspect find_application` and finish read-only summary | Real product + real Ollama model + real EVO-Studio | **PASS** (`COMPLETED`, `ACCEPTED`, 1 tool call, 385.86 s tool+model time) | `agent-simple-success.json`, `agent-simple-run.log` |
| AGENT-02 | Longer real-agent Preferences workflow (19 completed desktop tool calls; all tools completed, model closed dialog via semantic Cancel, then script deadline hit while session was still `RUNNING` before final summary) | Real product + Qwen3.8 + real EVO-Studio | **PARTIAL / timeout** (not counted as completed acceptance) | `agent-preferences-workflow-timeout.json`, `agent-preferences-workflow-timeout.log` |

### 6.3 Real EVO-Studio RCP acceptance details

- Actual product executable: `/home/petr/git/evo-studio-221126/product/eu.kalafatic.dstudio.product/target/products/eu.kalafatic.dstudio.product.id/linux/gtk/x86_64/evostudio`
- Launched with isolated `user.home` and workspace under `/tmp/opencode/evo-studio-live-2ad3142c-6038114814510149164/` (workspace/home) and isolated TEIP port; no production EVO-Studio configuration was modified.
- **RCP-01** accessible pages enumerated: `[Ant, General, Help, Install/Update, Java, Run/Debug, Version Control (Team)]`.
  - No `Models` preference page exists in the actual EVO-Studio Preferences dialog; `Models` is a top-level menu in this product. The absence is asserted and reported honestly rather than claiming a nonexistent page.
  - General visible controls observed: `Always run in background=true`, `Keep next/previous editor, view and perspectives dialog open=false`, `Show heap status=false`, `Rename resource inline if available=true`, `Select on hover=false enabled=false`, `Open when using arrow keys=false enabled=false`, `Double click` checked, `Single click` unchecked; editable text values `[Search filter placeholder, 1000, 5]`.
  - Bounded tree: 241 nodes; tree latency 893 ms; Preferences closed via semantic `Cancel`, no modification/save.
- **RCP-02** `Show heap status`: original `false` → pending (unsaved) `true` → after `desktop_commit(confirm=true, risk=persistent)` via `Apply and Close`, reopen confirms `true` → restored `false` and verified after reopen. All changes were confined to the isolated test configuration and restored.
- **RCP-03** triggered `Reset Perspective`; dialog `Reset Perspective ` with tree nodes 22 and buttons `[No, Reset Perspective]`; closed safely via `No`; application returned to main window.
- **RCP-04** two windows identified: `0x4400fde 'Untitled'` and `0x440000f 'EVO-Studio '`; target activated/maximized/closed; original window bounds remained unchanged.
- Captured evidence screenshot of the real EVO-Studio Preferences General page: `/tmp/evo-llm-benchmark/desktop-automation/evidence/evo-studio-preferences-general.png` (694×798 PNG); full tree JSON: `evo-studio-preferences-general-tree.json`, `evo-studio-preferences-tree.json`.

### 6.4 Headless EVO-Code product HTTP tool acceptance timings (final source build)

From `headless-product-http-tools.json` (real EVO-Studio + built `evo-code-headless` product, isolated configuration):

| Operation | Latency |
|---|---:|
| Wait for EVO-Studio main window | 1241 ms |
| Find application | 355 ms |
| Activate window | 70 ms |
| Find Preferences menu item | 2695 ms |
| Activate Preferences menu item | 617 ms |
| Wait for Preferences window | 270 ms |
| Find `General` page at default depth | 1978 ms |
| Select `General` page | 286 ms |
| Get bounded tree (241 nodes) at defaults | 1039 ms |
| Screenshot (window capture / attachment) | 204 ms |
| Semantic Cancel | 582 ms |
| Total tool flow result | **PASS**, dialog closed after Cancel |

Real EVO-Studio preference controls and values were independently confirmed by the HTTP tool test (`Always run in background`, `Show heap status`, `1000`, `5`) before semantic Cancel.

### 6.5 Other measured latencies

- Generic real desktop live test: screenshot 640×360 = 214 ms; zenity AT-SPI tree 17 nodes = 330 ms; semantic set-value 136 ms; window management activate/move/minimize/restore/close verified.
- EVO-Studio evidence collector: window discovery including launch wait 4704 ms; full Preferences tree 1945 ms; General tree 442 ms; screenshot 202 ms.
- RCP-01 Preferences tree: 241 nodes, 893 ms.

## 7. Independent review reconciliation

An independent read-only review was executed against the implementation. Most reported critical items were not present in the actual source and were rejected after line-by-line verification:

- No SWT/Workbench/Browser reference exists in the harness desktop package; SWT is confined to `eu.kalafatic.evocode.ui` (the RCP view).
- `withContextLock` uses explicit `tryLock`/`try/finally` unlock with timeout handling; no lock/resource leak path was found.
- There is no `executeCommand` or shell invocation in `DesktopAutomationService`. Wayland uses fixed executable names with argument lists and explicit absence handling; no shell interpolation.
- `clearPreview` and `dispose` already dispose the cached SWT `Image`.

Valid hardening items adopted:

- Increased bounded accessibility default search/tree depth for Eclipse/SWT hierarchy (20) and bounded tree defaults in tool/server APIs.
- Fixed real live failure in Ollama image serialization (data URL → raw base64 for Ollama).
- Converted persistent/destructive element-name classification from substring matching to word/phrase matching (so `Bookmarks` is not misclassified via `ok`), with tests.
- Added positive width/height validation for screenshot regions and tolerant boolean argument parsing for `sensitive`/`verifyScreenshot`.

## 8. Known limitations and unverified areas

- **Wayland live execution: NOT VERIFIED.** The Wayland backend is an honest optional-tool subset, unit-tested for capability honesty and absence handling. No real Wayland compositor session was available to execute it live. Native Wayland generic window management, mouse/pointer input and display enumeration are explicitly not supported and reported as limitations.
- **EVO-Studio `Models` preference page: BLOCKED by product UI discrepancy.** The actual materialized EVO-Studio Preferences dialog has no `Models` page; `Models` is a top-level menu. Acceptance verified existing pages/controls and reported this honestly instead of claiming a nonexistent page. Model UI behavior outside Preferences was not exhaustively tested.
- **Real local LLM full Preferences workflow: PARTIALLY VERIFIED.** The simple real-agent task completed (`COMPLETED`/`ACCEPTED`, 1 tool call). The longer multi-step Preferences task executed 19 completed desktop tool calls against real EVO-Studio, found/selected controls and closed via semantic Cancel, but the local `qwen3.8-bench-32k:latest` model exceeded the 1500 s acceptance script deadline while still `RUNNING` before producing its final summary. Deterministic headless product tool execution covers the same workflow end-to-end with PASS evidence.
- **Coordinate/visual fallback:** supported and reported honestly as `visual_coordinate`/unverified; visual recognition is not treated as semantic success. Screenshot verification only proves visual capture, not semantic correctness.
- **AT-SPI application coverage:** semantic operations depend on an application exporting AT-SPI; applications that do not expose accessibility trees require visual coordinates or explicit failure reporting.
- **X11 window management:** EWMH behavior depends on the running window manager; the acceptance environment was GNOME/Mutter on X11. No X11 session robustness across all WMs is claimed.
- **SWT in-process bridge:** evaluated but not implemented. Generic AT-SPI exposed Eclipse/EVO-Studio menus, Preferences tree, table cells, checkboxes, radio buttons, text fields, labels and buttons sufficiently for RCP-01..04. No demonstrated gap required a second SWT-specific mechanism.
- **RCP view interactivity:** registration and instantiation in the real EVO-Code workbench were verified; the view consumes the same tested read-only HTTP endpoints, but manual pixel-level interaction with the view was not part of automated acceptance.
- **Secret handling:** explicit `sensitive=true` and password-role values are redacted. Clipboard reads return clipboard text by design when explicitly requested; applications that display secrets outside those mechanisms are outside automatic redaction scope.
- **Real Qwen multi-step latency:** local model/model-response timing is slow in this environment; this is a model/environment limitation, not a desktop tool failure.

## 9. Exact status classifications

- **IMPLEMENTED**: Desktop automation shared service, X11 backend, honest Wayland subset, AT-SPI native provider, desktop tools, configuration, tool/agent integration (including vision delivery and Ollama image serialization), read-only server API/client, RCP view, web view, tests, architecture discovery/plan/report docs.
- **BUILD VERIFIED**: `mvn -B verify` → `Tests run: 507, Failures: 0, Errors: 0, Skipped: 6`, `BUILD SUCCESS`.
- **UNIT TEST VERIFIED**: `DesktopAutomationUnitTest` 8/8, `DesktopVisionDeliveryTest` 2/2, `OllamaProviderTest` 13/13 (including image serialization test), updated desktop persistence-name assertions.
- **INTEGRATION VERIFIED**: `DesktopAgentLoopIntegrationTest` 3/3, `DesktopServerApiTest` 1/1, `FrontendDeliveryTest` 9/9, `RcpWorkbenchSmokeTest` 1/1, and headless `evo-code-headless` product HTTP tool flow PASS.
- **REAL DESKTOP VERIFIED**: X11 + AT-SPI live `zenity` and `mousepad` tests 3/3 PASS on final source (semantic tree/value/input, coordinate honesty, stale refs, timeout/cancel, window management).
- **REAL SWT/RCP VERIFIED**: Actual materialized EVO-Studio product RCP-01..RCP-04 4/4 PASS on isolated configuration, including setting persistence and restore; real EVO-Code workbench view registration/instantiation PASS.
- **REAL EVO-Code AGENT/INTERFACE VERIFIED (partial scope)**: Real headless EVO-Code product + real local Qwen3.8 agent simple read-only tool task `COMPLETED`/`ACCEPTED`; multi-step Preferences LLM run `PARTIALLY VERIFIED` due script deadline, while deterministic product HTTP tool flow is fully verified.
- **REAL WAYLAND VERIFIED**: `NOT VERIFIED` (no live Wayland session; subset implemented and unit-tested only).
- **PARTIALLY IMPLEMENTED / EXPLICITLY LIMITED**: Wayland support (detected optional-tool subset only; no native Wayland window management or pointer input).
- **BLOCKED (acceptance item)**: `Models` preference page acceptance in EVO-Studio — page does not exist in the actual product UI; documented rather than fabricated.
- **NOT IMPLEMENTED (by design)**: In-process SWT bridge, generic native Wayland window management/pointer input, production Python/Node/Spring/browser framework. No second runtime/service/registry/event bus was introduced.

## 10. Evidence and manual verification

Evidence directory:

```text
/tmp/evo-llm-benchmark/desktop-automation/evidence/
/tmp/opencode/evo-desktop-live/evidence/
```

Key evidence files:

- `full-mvn-verify.log` — final full build/test result.
- `live-final-all.log`, `rcp-evo-studio-test.log`, `generic-desktop-live-test.log` — final live EVO-Studio and generic desktop test output.
- `evo-studio-preferences-general.png` — real EVO-Studio Preferences General page screenshot.
- `evo-studio-preferences-general-tree.json`, `evo-studio-preferences-tree.json`, `evo-studio-preferences-evidence.json` — real AT-SPI tree/control/latency evidence.
- `headless-product-http-tools.json`, `headless-product-http-tools-run.log` — deterministic real headless EVO-Code product tool execution against real EVO-Studio.
- `agent-simple-success.json`, `agent-simple-run.log` — real Qwen3.8 agent successful completion evidence.
- `agent-preferences-workflow-timeout.json`, `agent-preferences-workflow-timeout.log` — real Qwen3.8 longer workflow partial/timeout evidence.
- `rcp-workbench-smoke-test.log`, `frontend-delivery-test.log`, `server-api-test.log`, `agent-loop-integration-test.log`, `targeted-fixes-test.log`.

Manual reproduction commands:

```sh
# Full build/test (Java 25 + Maven wrapper)
cd /home/petr/git/evo-code-221126
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 \
PATH=/usr/lib/jvm/java-25-openjdk-amd64/bin:$PATH \
~/.m2/wrapper/dists/apache-maven-3.9.12/6068d197/bin/mvn -B verify

# Live X11/AT-SPI generic desktop tests
DISPLAY=:1 XAUTHORITY=/run/user/1000/gdm/Xauthority \
DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus EVO_CODE_DESKTOP_LIVE_TEST=1 \
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 \
PATH=/usr/lib/jvm/java-25-openjdk-amd64/bin:$PATH \
~/.m2/wrapper/dists/apache-maven-3.9.12/6068d197/bin/mvn -B verify \
-DfailIfNoTests=false -Dtest='DesktopLiveIntegrationTest'

# Real EVO-Studio RCP acceptance (isolated product workspace/home)
DISPLAY=:1 XAUTHORITY=/run/user/1000/gdm/Xauthority \
DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus \
EVO_CODE_DESKTOP_EVOSTUDIO_TEST=1 \
EVO_CODE_DESKTOP_EVOSTUDIO_PRODUCT=/home/petr/git/evo-studio-221126/product/eu.kalafatic.dstudio.product/target/products/eu.kalafatic.dstudio.product.id/linux/gtk/x86_64/evostudio \
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 \
PATH=/usr/lib/jvm/java-25-openjdk-amd64/bin:$PATH \
~/.m2/wrapper/dists/apache-maven-3.9.12/6068d197/bin/mvn -B verify \
-DfailIfNoTests=false -Dtest='DesktopEvoStudioLiveTest'
```

All tests use isolated temporary workspaces/home directories for EVO-Studio; no user EVO-Studio settings were modified.
