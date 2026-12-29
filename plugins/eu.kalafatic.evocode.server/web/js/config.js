/* EVO-Code independent configuration UI. Shared EvoCodeApi client; no configuration logic beyond presentation. */
"use strict";

const ec = {
  snapshot: null,
  working: null,
  clean: null,
  tab: "overview",
  validation: null,
  diagnostics: null,
  negotiation: null,
  providerTest: null,
  agentSelection: null,
  profileSelection: null,
  runtimeStatus: null,
};

const $ = (sel, root) => (root || document).querySelector(sel);
const el = (tag, attrs = {}, ...children) => {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === "class") node.className = v;
    else if (k === "text") node.textContent = v;
    else if (k.startsWith("on")) node.addEventListener(k.slice(2), v);
    else if (v === true) node.setAttribute(k, "");
    else if (v !== false && v != null) node.setAttribute(k, v);
  }
  for (const child of children) {
    if (child == null) continue;
    node.append(child.nodeType ? child : document.createTextNode(String(child)));
  }
  return node;
};
const deep = (v) => JSON.parse(JSON.stringify(v));
const stripDerived = (s) => {
  const c = deep(s);
  for (const k of ["defaults", "effective", "diagnostics", "validation", "configDirectory", "configFile"]) delete c[k];
  return c;
};
const human = (key) => String(key)
  .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
  .replace(/[_-]+/g, " ")
  .replace(/\b\w/g, (c) => c.toUpperCase());
const isScalar = (v) => v === null || ["string", "number", "boolean"].includes(typeof v);
const isScalarArray = (v) => Array.isArray(v) && v.every(isScalar);

function setPath(obj, path, value) {
  let cur = obj;
  for (let i = 0; i < path.length - 1; i++) {
    const p = path[i];
    if (cur[p] == null || typeof cur[p] !== "object") cur[p] = {};
    cur = cur[p];
  }
  cur[path[path.length - 1]] = value;
}

function toast(text, kind) {
  const node = $("#ec-toast");
  node.textContent = text;
  node.className = "evocfg-toast" + (kind === "err" ? " err" : "");
  clearTimeout(toast._t);
  toast._t = setTimeout(() => node.classList.add("hidden"), 3600);
}
function banner(text, kind) {
  const node = $("#ec-banner");
  if (!text) { node.className = "evocfg-banner hidden"; return; }
  node.textContent = text;
  node.className = "evocfg-banner" + (kind ? " " + kind : "");
}
async function api(path, opts = {}) {
  const method = opts.method || (opts.body ? "POST" : "GET");
  try {
    if (method === "GET") return await EvoCodeApi.get(path);
    return await EvoCodeApi.post(path, opts.body || {});
  } catch (e) {
    if (e.status === 401) {
      banner("Authentication required: enter the EVO-Code server bearer token with Key.", "error");
    }
    throw e;
  }
}

function markDirty() {
  const dirty = JSON.stringify(ec.working) !== JSON.stringify(ec.clean);
  const pill = $("#ec-dirty");
  pill.textContent = dirty ? "unsaved changes" : "saved";
  pill.className = "evocfg-pill " + (dirty ? "evocfg-dirty" : "evocfg-clean");
  renderSide();
}
function renderSide() {
  if (!ec.snapshot) return;
  $("#ec-path").textContent = ec.snapshot.configFile || "—";
  $("#ec-rev").textContent = "revision " + (ec.working?.revision ?? "—");
  const life = $("#ec-lifecycle");
  life.innerHTML = "";
  if (!ec.working) { life.textContent = "No configuration loaded."; return; }
  const ctx = ec.working.context || {};
  const gen = ec.working.generation || {};
  const vals = [
    ["Active profile", ec.working.activeProfile || "DEFAULT"],
    ["Default model alias", ec.working.models?.defaultModelAlias || "—"],
    ["Harness context", String(ctx.maxHarnessContextTokens ?? "—") + " tok"],
    ["Output reservation", String(ctx.outputReservationTokens ?? "—") + " tok"],
    ["Generation budget", String(gen.outputTokenBudget ?? "—") + " tok"],
    ["Agents", Object.keys(ec.working.agents || {}).join(", ") || "—"],
  ];
  const kv = el("div", { class: "evocfg-kv" });
  for (const [k, v] of vals) kv.append(el("span", { class: "k", text: k }), el("span", { class: "v", text: v }));
  life.append(kv);
  const val = $("#ec-validation");
  val.innerHTML = "";
  if (!ec.validation) { val.textContent = "Not validated yet. Press Validate."; return; }
  val.append(el("div", { class: "evocfg-muted", text: ec.validation.valid ? "Configuration is valid" : "Configuration has validation errors" }));
  const issues = ec.validation.issues || [];
  if (!issues.length) val.append(el("div", { class: "evocfg-muted", text: "No issues reported." }));
  for (const issue of issues) {
    val.append(el("div", { class: "evocfg-issue" + (issue.severity === "warning" ? " warning" : "") },
      el("strong", { text: issue.path + " (" + (issue.owner || "EVO-CODE") + "): " }), issue.message));
  }
}

// ------------------------------------------------------------ form renderer
function renderField(parent, label, value, onChange, bool) {
  const row = el("div", { class: "evocfg-field" + (bool ? " evocfg-bool" : "") });
  row.append(el("label", { text: human(label) }));
  let input;
  if (typeof value === "boolean") {
    input = el("input", { type: "checkbox" });
    input.checked = value;
    input.addEventListener("change", () => onChange(input.checked));
  } else if (typeof value === "number") {
    input = el("input", { type: "number", step: "any" });
    input.value = String(value);
    input.addEventListener("input", () => {
      const n = Number(input.value);
      onChange(Number.isFinite(n) ? n : 0);
    });
  } else {
    input = el("input", { type: "text" });
    input.value = value == null ? "" : String(value);
    input.addEventListener("input", () => onChange(input.value));
  }
  row.append(input);
  parent.append(row);
}

function renderValueForm(parent, obj, path) {
  if (obj == null || typeof obj !== "object" || Array.isArray(obj)) {
    renderField(parent, path[path.length - 1] || "value", obj, (v) => { setPath(ec.working, path, v); markDirty(); });
    return;
  }
  for (const [key, value] of Object.entries(obj)) {
    const childPath = [...path, key];
    if (value != null && typeof value === "object" && !Array.isArray(value)) {
      const group = el("fieldset", { class: "evocfg-group" });
      group.append(el("legend", { text: human(key) }));
      renderValueForm(group, value, childPath);
      parent.append(group);
    } else if (isScalarArray(value)) {
      renderField(parent, key + " (comma separated)", value.join(", "), (v) => {
        const arr = v.split(",").map((s) => s.trim()).filter((s) => s.length > 0);
        setPath(ec.working, childPath, arr);
        markDirty();
      });
    } else if (Array.isArray(value)) {
      const group = el("fieldset", { class: "evocfg-group" });
      group.append(el("legend", { text: human(key) + " (items)" }));
      value.forEach((item, idx) => {
        if (item && typeof item === "object" && !Array.isArray(item)) {
          const sub = el("div", { class: "evocfg-subgroup" });
          sub.append(el("div", { class: "evocfg-subtitle", text: "Item " + (idx + 1) }));
          renderValueForm(sub, item, [...childPath, idx]);
          group.append(sub);
        } else {
          renderValueForm(group, item, [...childPath, idx]);
        }
      });
      parent.append(group);
    } else {
      renderField(parent, key, value, (v) => { setPath(ec.working, childPath, v); markDirty(); });
    }
  }
}

function section(title, help) {
  const s = el("section", { class: "evocfg-section" });
  s.append(el("h2", { text: title }));
  if (help) s.append(el("p", { class: "evocfg-help", text: help }));
  return s;
}
function kvTable(rows, headers) {
  const wrap = el("div", { class: "evocfg-table-wrap" });
  const table = el("table", { class: "evocfg-table" });
  const thead = el("thead");
  const tr = el("tr");
  for (const h of headers) tr.append(el("th", { text: h }));
  thead.append(tr);
  const tbody = el("tbody");
  for (const row of rows) {
    const r = el("tr");
    for (const cell of row) r.append(el("td", {}, cell == null ? "—" : String(cell)));
    tbody.append(r);
  }
  table.append(thead, tbody);
  wrap.append(table);
  return wrap;
}
function label(parent, text) { parent.append(el("div", { class: "evocfg-muted", text })); }

// ------------------------------------------------------------ tabs
function renderOverview(container) {
  const s = section("Overview", "Active provider, selected model, harness health, actual effective agent settings and ENR-reported runtime capabilities.");
  const d = ec.diagnostics || {};
  const card = el("div", { class: "evocfg-grid" });
  const hc = el("div", { class: "evocfg-card" });
  hc.append(el("h3", { text: "Harness" }));
  const kv = el("div", { class: "evocfg-kv" });
  const vals = [
    ["Owner", "EVO-CODE"],
    ["Config file", ec.snapshot?.configFile || "—"],
    ["Revision", ec.working.revision],
    ["Active profile", ec.working.activeProfile || "DEFAULT"],
    ["Default provider", ec.working.models?.defaultProvider || "—"],
    ["Default model alias", ec.working.models?.defaultModelAlias || "—"],
    ["ENR negotiation endpoint", d.enrEndpoint || ec.working.providers?.enr?.endpoint || "—"],
    ["Runtime status", ec.runtimeStatus ? (ec.runtimeStatus.ready ? "READY" : "DEGRADED") : "—"],
  ];
  for (const [k, v] of vals) kv.append(el("span", { class: "k", text: k }), el("span", { class: "v", text: String(v ?? "—") }));
  hc.append(kv);
  card.append(hc);
  if (ec.negotiation || d.lastNegotiation?.status) {
    const n = ec.negotiation || d.lastNegotiation;
    const nc = el("div", { class: "evocfg-card" });
    nc.append(el("h3", { text: "Last runtime negotiation" }));
    nc.append(kvTable([
      ["Status", n.status], ["ENR status", n.enr?.status || "—"], ["Requested alias", n.requestedAlias || "—"],
      ["ENR model", n.requestedEnrModel || "—"], ["Required context", n.requiredContext || "—"],
      ["Effective context", n.effectiveContext || "—"], ["Available input", n.availableInputContext || "—"],
      ["Capabilities", (n.capabilities || []).join(", ")], ["Reason", n.reason || "—"],
    ], ["Field", "Value"]));
    card.append(nc);
  }
  s.append(card);
  s.append(el("h3", { text: "Effective agent configuration" }));
  const agents = ec.working.agents || {};
  s.append(kvTable(Object.entries(agents).map(([role, a]) => [
    role, a.model || "—", a.contextTokens || "—", a.outputBudget || "—",
    a.permissions?.write ? "read/write" : "read-only",
    a.permissions?.shell ? "shell" : "no shell",
    a.permissions?.osWorkspaceIsolation || "—",
  ]), ["Agent", "Model", "Context", "Output budget", "Source access", "Shell", "Isolation"]));
  const bar = el("div", { class: "evocfg-toolbar" });
  bar.append(el("button", { class: "evocfg-btn", text: "Refresh harness diagnostics", onclick: refreshDiagnostics }));
  s.append(bar);
  container.append(s);
}

function renderProviders(container) {
  const s = section("Providers", "Provider registration, endpoints, API protocol, authentication references (never secret values), timeouts, retry policies, streaming, tool-call support and parameter mapping.");
  const grid = el("div", { class: "evocfg-grid" });
  renderValueForm(grid, ec.working.providers || {}, ["providers"]);
  s.append(grid);
  const bar = el("div", { class: "evocfg-toolbar" });
  bar.append(el("button", { class: "evocfg-btn", text: "Test provider connectivity", onclick: testProviders }));
  s.append(bar);
  if (ec.providerTest) {
    s.append(kvTable(ec.providerTest.map((r) => [r.id, r.ok ? "REACHABLE" : "FAILED", r.detail]), ["Provider", "Result", "Details"]));
  }
  container.append(s);
}

function renderModels(container) {
  const s = section("Models", "Default model, aliases, model-to-provider mapping, capability-based routes, fallback models, context/output requirements and agent-specific model selection.");
  const grid = el("div", { class: "evocfg-grid" });
  renderValueForm(grid, ec.working.models || {}, ["models"]);
  s.append(grid);
  s.append(el("h3", { text: "Routing matrix" }));
  const models = ec.working.models || {};
  const rows = Object.keys(models.aliases || {}).map((alias) => {
    const route = models.routes?.[alias] || {};
    return [alias, models.aliases?.[alias] || "—", models.modelToProvider?.[alias] || "—",
      route.requiredContext || "—", route.reservedOutput || "—",
      (route.requiredCapabilities || []).join(", "), (route.fallbackModels || []).join(", ")];
  });
  s.append(kvTable(rows, ["Alias", "Model", "Provider", "Required context", "Reserved output", "Capabilities", "Fallbacks"]));
  container.append(s);
}

function renderAgents(container) {
  const s = section("Agents", "Default agent profiles: model, context, output, reasoning, timeouts, permissions and delegation. Strict read-only roles require OS-level workspace isolation.");
  const agents = ec.working.agents || {};
  const roles = Object.keys(agents);
  if (!ec.agentSelection || !roles.includes(ec.agentSelection)) ec.agentSelection = roles.includes("ARCHITECT") ? "ARCHITECT" : roles[0];
  const bar = el("div", { class: "evocfg-toolbar" });
  const sel = el("select");
  for (const r of roles) sel.append(el("option", { value: r, text: r }));
  sel.value = ec.agentSelection || "";
  sel.addEventListener("change", () => { ec.agentSelection = sel.value; render(); });
  bar.append(el("label", { text: "Agent" }), sel);
  const input = el("input", { type: "text", placeholder: "new agent id" });
  input.style.width = "170px";
  bar.append(input,
    el("button", { class: "evocfg-btn", text: "Add agent", onclick: () => {
      const id = input.value.trim().replace(/[^A-Za-z0-9_.-]/g, "_").toUpperCase();
      if (!id) return toast("Enter an agent id", "err");
      if (ec.working.agents[id]) return toast("Agent already exists", "err");
      ec.working.agents[id] = deep(ec.working.agents.BUILD || {});
      ec.agentSelection = id; markDirty(); render();
    } }),
    el("button", { class: "evocfg-btn evocfg-danger", text: "Delete agent", onclick: () => {
      if (["ARCHITECT", "BUILD", "TESTER", "REVIEWER"].includes(ec.agentSelection)) return toast("Built-in agents cannot be deleted", "err");
      delete ec.working.agents[ec.agentSelection];
      ec.agentSelection = null; markDirty(); render();
    } }));
  s.append(bar);
  if (ec.agentSelection && agents[ec.agentSelection]) {
    const p = el("div");
    renderValueForm(p, agents[ec.agentSelection], ["agents", ec.agentSelection]);
    s.append(p);
  }
  s.append(el("h3", { text: "Agent permission summary" }));
  s.append(kvTable(Object.entries(agents).map(([role, a]) => [
    role, a.model, a.reasoning?.enabled ? (a.reasoning.level || "on") : "off",
    a.permissions?.read ? "yes" : "no", a.permissions?.write ? "yes" : "no",
    a.permissions?.shell ? "yes" : "no", a.permissions?.build ? "yes" : "no",
    a.permissions?.test ? "yes" : "no", a.permissions?.delegate ? "yes" : "no",
    a.permissions?.filesystemAccess || "—", a.permissions?.osWorkspaceIsolation || "—",
    a.timeoutSeconds,
  ]), ["Agent", "Model", "Reasoning", "Read", "Write", "Shell", "Build", "Test", "Delegate", "Filesystem", "OS isolation", "Timeout s"]));
  container.append(s);
}

function renderContext(container) {
  const s = section("Context", "Harness context, input/output/tool/system reservations, safety margin, compaction, overflow behavior and runtime context verification.");
  const grid = el("div", { class: "evocfg-grid" });
  renderValueForm(grid, ec.working.context || {}, ["context"]);
  s.append(grid);
  s.append(el("h3", { text: "Runtime negotiation with ENR (ENR owns allocation)" }));
  const bar = el("div", { class: "evocfg-toolbar" });
  const aliases = Object.keys(ec.working.models?.aliases || {});
  const aliasSel = el("select");
  for (const a of aliases) aliasSel.append(el("option", { value: a, text: a }));
  if (ec.working.models?.defaultModelAlias) aliasSel.value = ec.working.models.defaultModelAlias;
  const ctxInput = el("input", { type: "number", value: String(ec.working.context?.maxHarnessContextTokens || 32768) });
  ctxInput.style.width = "110px";
  const outInput = el("input", { type: "number", value: String(ec.working.context?.outputReservationTokens || 4096) });
  outInput.style.width = "100px";
  bar.append(el("label", { text: "Model alias" }), aliasSel,
    el("label", { text: "Required context" }), ctxInput,
    el("label", { text: "Reserved output" }), outInput,
    el("button", { class: "evocfg-btn", text: "Negotiate with ENR", onclick: async () => {
      try {
        ec.negotiation = await api("/api/v1/config/negotiate", { method: "POST", body: {
          model: aliasSel.value, requiredContext: Number(ctxInput.value),
          reservedOutput: Number(outInput.value), requiredCapabilities: ["chat", "streaming", "tool_calling"],
        } });
        render();
      } catch (e) { banner(e.message, "error"); toast(e.message, "err"); }
    } }));
  s.append(bar);
  if (ec.negotiation) {
    const n = ec.negotiation;
    s.append(kvTable([
      ["status", n.status], ["ENR status", n.enr?.status || "—"], ["requested aliases", n.requestedAlias || "—"],
      ["ENR model", n.requestedEnrModel || "—"], ["requiredContext", n.requiredContext],
      ["effectiveContext", n.effectiveContext], ["availableInputContext", n.availableInputContext],
      ["harnessEffectiveInputContext", n.harnessEffectiveInputContext ?? "—"],
      ["capabilities", (n.capabilities || []).join(", ")], ["reason", n.reason],
    ], ["Negotiation field", "Value"]));
    if ((n.conflicts || []).length) {
      s.append(kvTable(n.conflicts.map((c) => [c.field, c.owner, c.requested, c.effective, c.message]),
        ["Conflict field", "Setting owner", "Requested", "Effective", "Required action"]));
    }
  }
  container.append(s);
}

function renderPermissions(container) {
  const s = section("Permissions", "Read/write, shell, process, build/test, delegation, filesystem policy, workspace restrictions, destructive-operation protection and OS isolation.");
  const grid = el("div", { class: "evocfg-grid" });
  renderValueForm(grid, ec.working.permissions || {}, ["permissions"]);
  s.append(grid);
  container.append(s);
}

function renderOrchestration(container) {
  const s = section("Orchestration", "Agent delegation, maximum depth, child timeout, parent/child communication, failure propagation, result aggregation, independent verification, retries and cancellation.");
  const grid = el("div", { class: "evocfg-grid" });
  renderValueForm(grid, ec.working.orchestration || {}, ["orchestration"]);
  s.append(grid);
  container.append(s);
}

function renderProfiles(container) {
  const s = section("Profiles", "Built-in DEFAULT, ARCHITECTURE, PROGRAMMING, TESTING, CODE_REVIEW, LONG_RUNNING_AGENT and MODEL_SPECIFIC plus user profiles. EVO-Code profiles never modify ENR profiles.");
  const profiles = ec.working.profiles || {};
  const keys = Object.keys(profiles);
  if (!ec.profileSelection || !keys.includes(ec.profileSelection)) {
    ec.profileSelection = ec.working.activeProfile || keys[0];
    if (!keys.includes(ec.profileSelection)) ec.profileSelection = keys[0];
  }
  const bar = el("div", { class: "evocfg-toolbar" });
  const activeSel = el("select");
  for (const k of keys) activeSel.append(el("option", { value: k, text: k }));
  activeSel.value = ec.working.activeProfile || "DEFAULT";
  activeSel.addEventListener("change", () => { ec.working.activeProfile = activeSel.value; markDirty(); renderSide(); });
  bar.append(el("label", { text: "Active profile" }), activeSel);
  const editSel = el("select");
  for (const k of keys) editSel.append(el("option", { value: k, text: k }));
  editSel.value = ec.profileSelection || "";
  editSel.addEventListener("change", () => { ec.profileSelection = editSel.value; render(); });
  bar.append(el("label", { text: "Edit profile" }), editSel);
  const nameInput = el("input", { type: "text", placeholder: "new profile name" });
  nameInput.style.width = "170px";
  bar.append(nameInput,
    el("button", { class: "evocfg-btn", text: "Add profile", onclick: () => {
      const id = nameInput.value.trim().replace(/[^A-Za-z0-9_.-]/g, "_");
      if (!id) return toast("Enter a profile name", "err");
      if (ec.working.profiles[id]) return toast("Profile already exists", "err");
      ec.working.profiles[id] = { description: "", builtIn: false, overrides: {} };
      ec.profileSelection = id; markDirty(); render();
    } }),
    el("button", { class: "evocfg-btn evocfg-danger", text: "Delete profile", onclick: () => {
      const id = ec.profileSelection;
      if (!id || id === ec.working.activeProfile) return toast("Cannot delete active profile", "err");
      if (profiles[id]?.builtIn) return toast("Built-in profiles cannot be deleted", "err");
      delete ec.working.profiles[id]; ec.profileSelection = ec.working.activeProfile; markDirty(); render();
    } }));
  s.append(bar);
  if (ec.profileSelection && profiles[ec.profileSelection]) {
    const p = el("div");
    renderValueForm(p, profiles[ec.profileSelection], ["profiles", ec.profileSelection]);
    s.append(p);
  }
  container.append(s);
}

function renderDiagnostics(container) {
  const s = section("Diagnostics", "Validation, effective settings, provider compatibility, runtime negotiation and configuration errors. ENR-reported runtime values are displayed separately from EVO-Code harness settings.");
  const bar = el("div", { class: "evocfg-toolbar" });
  bar.append(el("button", { class: "evocfg-btn", text: "Run validation", onclick: validateConfig }),
    el("button", { class: "evocfg-btn", text: "Refresh diagnostics", onclick: refreshDiagnostics }));
  s.append(bar);
  const val = ec.validation;
  if (val) {
    s.append(el("h3", { text: "Validation (" + (val.valid ? "valid" : "invalid") + ")" }));
    const issues = val.issues || [];
    s.append(issues.length ? kvTable(issues.map((i) => [i.severity, i.owner || "EVO-CODE", i.path, i.message]), ["Severity", "Owner", "Path", "Message"]) : el("p", { class: "evocfg-muted", text: "No validation issues." }));
  }
  s.append(el("h3", { text: "Harness effective settings" }));
  s.append(el("div", { class: "evocfg-json", text: JSON.stringify(ec.diagnostics?.effective || ec.working, null, 2) }));
  s.append(el("h3", { text: "Last ENR negotiation" }));
  const n = ec.negotiation || ec.diagnostics?.lastNegotiation;
  s.append(el("div", { class: "evocfg-json", text: n ? JSON.stringify(n, null, 2) : "No negotiation yet." }));
  s.append(el("h3", { text: "Diagnostic snapshot" }));
  s.append(el("div", { class: "evocfg-json", text: JSON.stringify(ec.diagnostics || {}, null, 2) }));
  container.append(s);
}

function renderConfiguration(container) {
  const s = section("Configuration", "EVO-Code-owned persistence: atomic save, backups, rollback, import/export and defaults restore. No service is restarted automatically.");
  const kv = el("div", { class: "evocfg-kv" });
  const vals = [
    ["Owner", "EVO-CODE"], ["schemaVersion", ec.working.schemaVersion], ["Revision", ec.working.revision],
    ["Config directory", ec.snapshot?.configDirectory || "—"], ["Config file", ec.snapshot?.configFile || "—"],
    ["Backup directory", ec.snapshot?.diagnostics?.backupDirectory || el("span", { text: "—" })],
  ];
  for (const [k, v] of vals) kv.append(el("span", { class: "k", text: k }), el("span", { class: "v" }, v instanceof Node ? v : String(v ?? "—")));
  s.append(kv);
  const bar = el("div", { class: "evocfg-toolbar" });
  const fileInput = el("input", { type: "file", accept: ".json,application/json" });
  fileInput.style.display = "none";
  fileInput.addEventListener("change", async () => {
    const file = fileInput.files && fileInput.files[0];
    if (!file) return;
    try {
      const parsed = JSON.parse(await file.text());
      for (const k of ["exportedAt", "exportMetadata", "defaults", "effective", "diagnostics", "validation", "configDirectory", "configFile", "owner"]) delete parsed[k];
      const res = await api("/api/v1/config/import", { method: "POST", body: { configuration: parsed, expectedRevision: ec.working.revision } });
      if (res.saved) { toast("Configuration imported and saved"); await load(); }
      else { ec.validation = res.validation; banner("Import validation failed", "error"); render(); }
    } catch (e) { banner(e.message, "error"); toast(e.message, "err"); }
    fileInput.value = "";
  });
  bar.append(
    el("button", { class: "evocfg-btn", text: "Export JSON", onclick: async () => {
      try {
        const exp = await api("/api/v1/config/export");
        const blob = new Blob([JSON.stringify(exp, null, 2)], { type: "application/json" });
        const a = el("a", { href: URL.createObjectURL(blob), download: "evo-code-config-export.json" });
        document.body.append(a); a.click(); a.remove(); toast("Exported EVO-Code configuration");
      } catch (e) { toast(e.message, "err"); }
    } }),
    el("button", { class: "evocfg-btn", text: "Import JSON", onclick: () => fileInput.click() }),
    fileInput,
    el("button", { class: "evocfg-btn", text: "Refresh", onclick: load }),
  );
  s.append(bar);
  s.append(el("h3", { text: "Backups and rollback" }));
  const backups = ec.snapshot?.diagnostics?.backups || [];
  if (!backups.length) s.append(el("p", { class: "evocfg-muted", text: "No backups yet. A backup is created automatically before every save/reset/rollback." }));
  else {
    s.append(kvTable(backups.map((b) => [b.id, b.createdAt, b.bytes, el("button", { class: "evocfg-btn", text: "Rollback", onclick: async () => {
      if (!window.confirm("Roll back EVO-Code configuration to " + b.id + "?")) return;
      try {
        await api("/api/v1/config/rollback", { method: "POST", body: { backupId: b.id } });
        toast("Rolled back to " + b.id); await load();
      } catch (e) { banner(e.message, "error"); toast(e.message, "err"); }
    } })]), ["Backup id", "Created", "Bytes", "Action"]));
  }
  s.append(el("h3", { text: "Lifecycle impact" }));
  s.append(el("p", { class: "evocfg-help", text: "Provider endpoint changes require service restart/reconnect and are never restarted automatically. Agent, orchestration and routing changes apply to new sessions/requests. Conflict detection uses the configuration revision." }));
  container.append(s);
}

function render() {
  if (!ec.working) return;
  document.querySelectorAll("#ec-tabs button").forEach((b) => b.classList.toggle("active", b.dataset.tab === ec.tab));
  const container = $("#ec-content");
  container.innerHTML = "";
  switch (ec.tab) {
    case "overview": renderOverview(container); break;
    case "providers": renderProviders(container); break;
    case "models": renderModels(container); break;
    case "agents": renderAgents(container); break;
    case "context": renderContext(container); break;
    case "permissions": renderPermissions(container); break;
    case "orchestration": renderOrchestration(container); break;
    case "profiles": renderProfiles(container); break;
    case "diagnostics": renderDiagnostics(container); break;
    case "configuration": renderConfiguration(container); break;
  }
  renderSide();
}

async function load() {
  try {
    $("#ec-conn").textContent = "connected " + location.origin;
    ec.snapshot = await api("/api/v1/config");
    ec.clean = stripDerived(ec.snapshot);
    ec.working = deep(ec.clean);
    ec.validation = ec.snapshot.validation || null;
    ec.diagnostics = ec.snapshot.diagnostics || null;
    const coreDiag = ec.diagnostics || {};
    try { ec.runtimeStatus = await api("/api/v1/status"); } catch { ec.runtimeStatus = null; }
    banner("");
    render();
  } catch (e) {
    $("#ec-conn").textContent = "disconnected";
    banner("Cannot load EVO-Code configuration: " + e.message, "error");
  }
}

async function refreshDiagnostics() {
  try {
    const d = await api("/api/v1/config/diagnostics");
    ec.diagnostics = d.diagnostics;
    ec.validation = d.validation;
    try { ec.runtimeStatus = await api("/api/v1/status"); } catch { /* optional */ }
    render(); toast("Diagnostics refreshed");
  } catch (e) { banner(e.message, "error"); toast(e.message, "err"); }
}

async function validateConfig() {
  try {
    ec.validation = await api("/api/v1/config/validate", { method: "POST", body: { configuration: ec.working } });
    renderSide();
    banner(ec.validation.valid ? "Configuration is valid." : "Configuration validation failed (" + (ec.validation.errorCount || 0) + " errors).",
      ec.validation.valid ? "ok" : "error");
    if (ec.tab === "diagnostics") render();
    toast(ec.validation.valid ? "Validation passed" : "Validation failed", ec.validation.valid ? "" : "err");
  } catch (e) { banner(e.message, "error"); toast(e.message, "err"); }
}

async function saveConfig() {
  const btn = $("#ec-save");
  btn.disabled = true;
  try {
    const res = await api("/api/v1/config/save", { method: "POST", body: {
      configuration: ec.working, expectedRevision: ec.clean.revision,
    } });
    if (!res.saved) {
      ec.validation = res.validation;
      banner("Configuration was not saved: validation failed.", "error");
      render(); return;
    }
    ec.snapshot = res.configuration;
    ec.clean = stripDerived(ec.snapshot);
    ec.working = deep(ec.clean);
    ec.validation = ec.snapshot.validation;
    ec.diagnostics = ec.snapshot.diagnostics;
    const life = res.lifecycle || {};
    banner("Saved revision " + res.revision + " — " + (life.message || "applied")
      + (life.requiresServiceRestart ? " · service restart required" : "")
      + (life.requiresAgentReload ? " · applies to new sessions" : ""), "ok");
    toast("EVO-Code configuration saved (revision " + res.revision + ")");
    render();
  } catch (e) {
    if (e.status === 409) {
      banner("Conflict: " + e.message + " — current revision was not overwritten. Press Reload to fetch the latest configuration.", "error");
    } else {
      banner("Save failed: " + e.message, "error");
    }
    toast(e.message, "err");
  } finally { btn.disabled = false; }
}

async function resetDefaults() {
  if (!window.confirm("Restore built-in EVO-Code DEFAULT configuration? A backup of the current configuration is created first.")) return;
  try {
    const res = await api("/api/v1/config/reset", { method: "POST", body: { expectedRevision: ec.clean.revision } });
    ec.snapshot = res.configuration;
    ec.clean = stripDerived(ec.snapshot);
    ec.working = deep(ec.clean);
    ec.validation = ec.snapshot.validation;
    ec.diagnostics = ec.snapshot.diagnostics;
    banner("Built-in EVO-Code defaults restored (revision " + res.revision + ").", "ok");
    toast("Defaults restored");
    render();
  } catch (e) { banner(e.message, "error"); toast(e.message, "err"); }
}

async function testProviders() {
  try {
    const list = await api("/api/v1/providers");
    const arr = Array.isArray(list) ? list : (list.providers || Object.values(list || {}));
    const results = [];
    for (const p of arr) {
      const id = p.id || p.providerId || p.name;
      if (!id) continue;
      try {
        const r = await api("/api/v1/providers/" + encodeURIComponent(id) + "/test", { method: "POST", body: {} });
        results.push({ id, ok: r.success !== false && r.reachable !== false && r.ok !== false, detail: JSON.stringify(r) });
      } catch (e) { results.push({ id, ok: false, detail: e.message }); }
    }
    if (!results.length) {
      for (const id of Object.keys(ec.working.providers || {})) results.push({ id, ok: false, detail: "Provider not exposed by runtime registry" });
    }
    ec.providerTest = results;
    render();
  } catch (e) {
    ec.providerTest = [{ id: "providers", ok: false, detail: e.message }];
    render();
  }
}

document.querySelectorAll("#ec-tabs button").forEach((b) => {
  b.addEventListener("click", () => { ec.tab = b.dataset.tab; render(); });
});
$("#ec-validate").addEventListener("click", validateConfig);
$("#ec-save").addEventListener("click", saveConfig);
$("#ec-reload").addEventListener("click", () => {
  if (JSON.stringify(ec.working) !== JSON.stringify(ec.clean)
    && !window.confirm("Discard unsaved EVO-Code configuration changes and reload from disk?")) return;
  load();
});
$("#ec-reset").addEventListener("click", resetDefaults);
$("#ec-token").addEventListener("click", () => {
  $("#ec-token-input").value = "";
  $("#ec-token-modal").classList.remove("hidden");
  $("#ec-token-input").focus();
});
$("#ec-token-cancel").addEventListener("click", () => $("#ec-token-modal").classList.add("hidden"));
$("#ec-token-apply").addEventListener("click", async () => {
  EvoCodeApi.setToken($("#ec-token-input").value.trim());
  $("#ec-token-modal").classList.add("hidden");
  await load();
});
load();
