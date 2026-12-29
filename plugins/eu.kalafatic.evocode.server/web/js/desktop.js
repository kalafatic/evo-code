/*
 * Desktop Automation WYSIWYG view. Read-only: observes the shared
 * DesktopAutomationService through /api/v1/desktop/* endpoints; all desktop actions
 * stay in the agent ToolEngine. No separate automation UI backend.
 */
(function () {
  "use strict";

  const $ = (id) => document.getElementById(id);
  let selectedWindowId = "";

  function sessionId() {
    // Same active-session record written by the existing chat view
    // (web/js/chat.js CHAT_SESSION_KEY); keeps the Desktop view session-scoped
    // without introducing a second session-selection mechanism.
    try {
      const raw = localStorage.getItem("evo-code.chat.session.v1");
      if (raw) {
        const parsed = JSON.parse(raw);
        return parsed && parsed.sessionId ? parsed.sessionId : "";
      }
    } catch (e) { /* ignore */ }
    return "";
  }

  function escapeHtml(value) {
    return String(value == null ? "" : value).replace(/[&<>"']/g,
      (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  }

  function setKv(id, rows) {
    const el = $(id);
    if (!el) return;
    el.innerHTML = rows.map(([k, v]) =>
      "<dt>" + escapeHtml(k) + "</dt><dd>" + escapeHtml(v) + "</dd>").join("");
  }

  async function refreshStatus() {
    const sid = sessionId();
    try {
      const status = await EvoCodeApi.get("/api/v1/desktop/status"
        + (sid ? "?sessionId=" + encodeURIComponent(sid) : ""));
      const caps = status.capabilities || {};
      $("da-conn").textContent = "connected · backend " + (caps.backend || "?")
        + " · " + (caps.sessionType || "?");
      $("da-conn").className = "da-pill";
      setKv("da-status", [
        ["Desktop available", String(!!caps.desktopAvailable) + " · enabled=" + String(!!caps.enabled)],
        ["Backend", (caps.backend || "unavailable") + " — " + (caps.backendDetail || "")],
        ["Session / environment", (caps.sessionType || "?") + " · " + (caps.desktopEnvironment || "?") + " · " + (caps.os || "")],
        ["Capabilities", "screenshot=" + !!caps.screenshotAvailable
          + " · input=" + !!caps.inputAvailable
          + " · windows=" + !!caps.windowManagementAvailable
          + " · accessibility=" + !!caps.accessibilityAvailable
          + " · clipboard=" + !!caps.clipboardAvailable],
        ["Limitations", (caps.limitations || []).join("; ") || "none"],
        ["Displays", (status.displays || []).map((d) =>
          (d.id || "?") + " " + JSON.stringify(d.bounds) + " scale " + d.scaleX + "x" + d.scaleY
        ).join(" · ") || "none"],
        ["Active window", status.activeWindow
          ? status.activeWindow.id + " · " + status.activeWindow.application + " · "
            + status.activeWindow.title + " · " + JSON.stringify(status.activeWindow.bounds)
          : "none"]
      ]);
      const tbody = $("da-windows");
      tbody.innerHTML = "";
      (status.windows || []).forEach((w) => {
        const tr = document.createElement("tr");
        tr.innerHTML = "<td>" + escapeHtml(w.id) + "</td><td>" + escapeHtml(w.application)
          + "</td><td>" + escapeHtml(w.title) + "</td><td>" + escapeHtml(w.pid)
          + "</td><td>" + escapeHtml(JSON.stringify(w.bounds)) + "</td><td>"
          + escapeHtml((w.active ? "active " : "") + (w.minimized ? "minimized " : "")
            + (w.maximized ? "maximized " : "") + (w.visible ? "visible" : "hidden"))
          + "</td>";
        tr.title = "Click to select for accessibility tree";
        tr.onclick = () => { selectedWindowId = w.id; refreshStatus(); };
        if (w.id === selectedWindowId) tr.style.background = "#e8f2ff";
        tbody.appendChild(tr);
      });
      const ctx = status.sessionContext || {};
      setKv("da-session", [
        ["Session", sid || "(select a session to see session-scoped state)"],
        ["Last operation", ctx.lastOperation || "—"],
        ["Strategy / verification", (ctx.lastStrategy || "—") + " / " + (ctx.lastVerification || "—")],
        ["Last error", ctx.lastError || "none"],
        ["Element references", ctx.elementReferenceCount == null ? "—" : String(ctx.elementReferenceCount)],
        ["Selected element", ctx.selectedElement
          ? ctx.selectedElement.ref + " · " + ctx.selectedElement.role + " '"
            + ctx.selectedElement.name + "'" : "—"],
        ["Last screenshot attachment", ctx.lastScreenshotAttachment || "—"]
      ]);
    } catch (e) {
      $("da-conn").textContent = "unavailable: " + e.message;
      $("da-conn").className = "da-pill da-err";
    }
  }

  async function captureScreenshot() {
    const sid = sessionId();
    try {
      const shot = await EvoCodeApi.get("/api/v1/desktop/screenshot?maxWidth=1100&maxHeight=700"
        + (sid ? "&sessionId=" + encodeURIComponent(sid) : ""));
      const img = $("da-shot");
      if (shot.imageDataUrl) {
        img.src = shot.imageDataUrl;
        img.hidden = false;
      }
      $("da-shot-info").textContent = "Screenshot " + shot.width + "×" + shot.height
        + " · " + shot.bytes + " bytes · " + shot.captureMs + " ms · strategy="
        + (shot.strategy || "visual_capture") + " · sha256=" + (shot.sha256 || "");
    } catch (e) {
      $("da-shot-info").textContent = "Screenshot failed: " + e.message;
    }
  }

  async function loadTree() {
    const sid = sessionId();
    let qs = [];
    if (sid) qs.push("sessionId=" + encodeURIComponent(sid));
    if (selectedWindowId) qs.push("windowId=" + encodeURIComponent(selectedWindowId));
    try {
      const tree = await EvoCodeApi.get("/api/v1/desktop/tree" + (qs.length ? "?" + qs.join("&") : ""));
      const scope = tree.scope || {};
      const lines = [];
      lines.push("scope: application=" + (scope.application || "")
        + " pid=" + (scope.pid == null ? "" : scope.pid)
        + " window=" + (scope.windowId || "")
        + " root=" + (scope.rootRole || "") + " '" + (scope.rootName || "") + "'"
        + " nodes=" + tree.nodeCount + " truncated=" + tree.truncated
        + " elapsed=" + tree.elapsedMs + "ms");
      (tree.entries || []).forEach((e) => {
        const indent = "  ".repeat(Math.min(e.depth || 0, 12));
        let line = indent + "[" + (e.role || "") + "] ";
        if (e.name) line += "'" + e.name + "' ";
        if (e.value != null) line += 'value="' + String(e.value).slice(0, 140) + '" ';
        line += "ref=" + (e.ref || "") + " states=" + JSON.stringify(e.states || [])
          + " actions=" + JSON.stringify(e.actions || []);
        if (e.bounds) line += " bounds=" + JSON.stringify(e.bounds);
        lines.push(line);
      });
      $("da-tree").textContent = lines.join("\n");
    } catch (e) {
      $("da-tree").textContent = "Accessibility tree unavailable: " + e.message;
    }
  }

  document.addEventListener("DOMContentLoaded", () => {
    $("da-refresh").onclick = refreshStatus;
    $("da-capture").onclick = captureScreenshot;
    $("da-tree-btn").onclick = loadTree;
    refreshStatus();
  });
})();
