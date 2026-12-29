# EVO Family Design System — EVO-Code Workbench

## Canonical stylesheet

`plugins/eu.kalafatic.evocode.server/web/evo-ui/css/evo.css` is the single canonical
EVO Family design system stylesheet served by EVO-Code at `/evo-ui/css/evo.css` (the
same HTTP origin as the API and the embedded SWT Browser page).

Rules:

- EVO-Code pages load it first: `evo-ui/css/evo.css` → product/shared layering.
- Product stylesheets (`css/app.css`, `shared/shell.css`, `css/settings.css`) and
  secondary pages (`settings.html`, `controlroom.html`, `help.html`) consume its
  tokens/components and must not redefine palette tokens.
- Light theme is the default (`:root`); dark theme is `[data-theme="dark"]`.
- Density is `[data-density="standard|comfortable|compact"]`; token changes drive
  tables, navigation, toolbars, panels, lists and logs.
- The file is delivered verbatim through `StaticContent` in every execution mode
  (PDE workspace bundle, packaged RCP product, headless, standalone web) and is
  covered by `FrontendDeliveryTest` and `HeadlessRuntimeWebTest`.
- EVO-Code is the consumption path implemented in this change. ENR and EVO-Studio
  remain the reference/product surfaces; bringing them onto this exact asset
  requires a shared distribution mechanism (single web origin or build-time
  source link) and was not performed here. No independently maintained copies were
  added to those repositories.

## SWT Browser delivery

The RCP editor embeds the same HTTP pages in the SWT `Browser` (WebKitGTK). The
stylesheet is plain CSS (custom properties, flexbox, grid) compatible with WebKitGTK,
served with `Cache-Control: no-cache`. `index.html` keeps a minimal inline safety
fallback (base background/foreground and `[hidden]`) so a constrained embedded
browser remains legible if external CSS is unavailable. `RcpMultiPageEditorChecks`
probes the live SWT document for the linked canonical stylesheet, the two-row shell
and applied theme colours.

## Workbench shell contract

- Two-row header: Row 1 brand/environment, primary pages, connection, notifications,
  chat, auth, density, theme, help, build; Row 2 workspace (+ new/open), repository,
  runtime, model, inference readiness, session.
- Three regions: collapsible/searchable grouped navigator, tabbed workbench, tabbed
  context inspector (Context / Session / Diagnostics).
- Resizable splitters and persisted panel visibility/sizes/active tabs.
- Bottom dock: Console / Events / Problems; normal / minimized / maximized / hidden;
  persisted category/state; console pause/resume, auto-scroll, clear, copy, export.
- Density modes persisted in `evo-code.density`; theme persisted in `evo-code.theme`.

## Keyboard shortcuts (web workbench)

| Shortcut | Action |
| --- | --- |
| `Ctrl+K` | Command palette |
| `Ctrl+B` | Toggle navigator |
| `Ctrl+Shift+B` | Toggle context inspector |
| `Ctrl+J` | Toggle / restore bottom panel |
| `Ctrl+Shift+D` | Cycle UI density |

Bridge functions used by the RCP editor (`evoCodeSwitchPage`, `evoCodePickFolder`,
`evoCodeSelectWorkspace`) are unchanged.
