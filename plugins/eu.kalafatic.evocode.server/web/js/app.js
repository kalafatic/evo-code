/**
 * EVO-Code Web application shell: navigation, tabs, modals, SSE wiring, connection state
 * model and the structured console. The backend is authoritative; this module only
 * presents it.
 */
window.EvoCodeApp = (function () {
    const state = {
        view: 'workspace',
        tabs: new Map(),   // tabId -> {title, render}
        activeTab: null,
        workspace: null,
        session: null,     // currently OPEN session (detail view)
        activeSession: null, // session used for tool executions
        seenEventIds: new Set(),
        connection: 'DISCONNECTED', // DISCONNECTED|CONNECTING|CONNECTED|INITIALIZING|READY|DEGRADED|ERROR
        identity: null,
        diagnostic: '',
        repository: null,  // selected repository of the active workspace
        // Single authoritative runtime/model selection shared by the top bar and the chat.
        selection: { runtimeId: null, modelId: null }
    };

    const DENSITY_MODES = ['standard', 'comfortable', 'compact'];
    const DENSITY_KEY = 'evo-code.density';
    const INSPECTOR_TAB_KEY = 'evo-code.inspector.tab';
    const BOTTOM_TAB_KEY = 'evo-code.bottom.tab';

    // ---- shared runtime/model selection (single source of truth) ----
    const selectionListeners = [];
    const workspaceListeners = [];
    const WORKSPACE_KEY = 'evo-code.workspace.id';

    function readSavedWorkspaceId() {
        try { return localStorage.getItem(WORKSPACE_KEY) || ''; } catch (e) { return ''; }
    }

    function saveWorkspaceId(id) {
        try {
            if (id) { localStorage.setItem(WORKSPACE_KEY, id); }
            else { localStorage.removeItem(WORKSPACE_KEY); }
        } catch (e) { /* storage unavailable */ }
    }

    function readSavedSelection() {
        try {
            const raw = localStorage.getItem('evo-code.chat.selection.v1');
            return raw ? JSON.parse(raw) : null;
        } catch (e) {
            return null;
        }
    }

    function getSelection() {
        return { runtimeId: state.selection.runtimeId, modelId: state.selection.modelId };
    }

    function setSelection(sel) {
        if (!sel) { return; }
        const next = {
            runtimeId: sel.runtimeId ? sel.runtimeId : state.selection.runtimeId,
            modelId: sel.modelId !== undefined ? sel.modelId : state.selection.modelId
        };
        const changed = next.runtimeId !== state.selection.runtimeId
            || next.modelId !== state.selection.modelId;
        state.selection = next;
        try {
            localStorage.setItem('evo-code.chat.selection.v1', JSON.stringify(next));
        } catch (e) { /* storage unavailable */ }
        if (changed) {
            selectionListeners.forEach((fn) => {
                try { fn(getSelection()); } catch (e) { /* listener failure isolated */ }
            });
            updateInspector();
        }
    }

    function onSelection(fn) {
        if (typeof fn !== 'function') { return; }
        selectionListeners.push(fn);
        try { fn(getSelection()); } catch (e) { /* initial call isolated */ }
    }

    /** Snapshot of the active workspace/repository setup shared by the top bar and chats. */
    function getWorkspaceContext() {
        const ws = state.workspace || null;
        const repo = state.repository || null;
        return {
            workspaceId: ws ? ws.id : '',
            workspaceName: ws ? (ws.name || ws.id) : '',
            workspaceRoot: ws ? (ws.rootPath || '') : '',
            workspaces: (state.workspaces || []).slice(),
            repositories: ws && ws.repositories ? ws.repositories.slice() : [],
            repositoryId: repo ? repo.id : '',
            repositoryName: repo ? (repo.name || repo.id) : '',
            repositoryPath: repo ? (repo.localPath || '') : '',
            sessionId: state.session ? state.session.id : ''
        };
    }

    function notifyWorkspaceContext() {
        const ctx = getWorkspaceContext();
        workspaceListeners.slice().forEach((fn) => {
            try { fn(ctx); } catch (e) { /* listener failure isolated */ }
        });
    }

    /** Subscribes to workspace/repository setup changes; returns an unsubscribe function. */
    function onWorkspaceContext(fn) {
        if (typeof fn !== 'function') { return () => {}; }
        workspaceListeners.push(fn);
        try { fn(getWorkspaceContext()); } catch (e) { /* initial call isolated */ }
        return () => {
            const index = workspaceListeners.indexOf(fn);
            if (index >= 0) { workspaceListeners.splice(index, 1); }
        };
    }

    // ---- per-model failure memory (guides the selector away from broken models) ----
    const MODEL_HEALTH_KEY = 'evo-code.model.health.v1';

    function readModelHealth() {
        try {
            const raw = localStorage.getItem(MODEL_HEALTH_KEY);
            return raw ? JSON.parse(raw) : {};
        } catch (e) {
            return {};
        }
    }

    function modelHealthKey(runtimeId, modelId) {
        return String(runtimeId || '') + '|' + String(modelId || '');
    }

    function modelHealth(runtimeId, modelId) {
        if (!runtimeId || !modelId) { return null; }
        return readModelHealth()[modelHealthKey(runtimeId, modelId)] || null;
    }

    function recordModelFailure(runtimeId, modelId, message) {
        if (!runtimeId || !modelId) { return; }
        try {
            const health = readModelHealth();
            health[modelHealthKey(runtimeId, modelId)] = {
                message: message || 'inference failed',
                at: new Date().toISOString()
            };
            localStorage.setItem(MODEL_HEALTH_KEY, JSON.stringify(health));
        } catch (e) { /* storage unavailable */ }
    }

    function clearModelHealth(runtimeId, modelId) {
        if (!runtimeId || !modelId) { return; }
        try {
            const health = readModelHealth();
            delete health[modelHealthKey(runtimeId, modelId)];
            localStorage.setItem(MODEL_HEALTH_KEY, JSON.stringify(health));
        } catch (e) { /* storage unavailable */ }
    }

    /** True when a runtime with this id is registered. */
    function hasRuntime(runtimeId) {
        return (state.runtimes || []).some((runtime) => runtime.id === runtimeId);
    }

    /** A different enabled Ollama-type runtime, used as a one-click recovery path. */
    function alternativeRuntime(currentId) {
        const runtimes = (state.runtimes || []).filter((runtime) =>
            runtime.enabled !== false && runtime.id !== currentId);
        return runtimes.find((runtime) => runtime.id === 'ollama')
            || runtimes.find((runtime) => runtime.type === 'ollama')
            || null;
    }

    /** Switches the top-bar runtime and selects a usable/loaded model for it. */
    function switchRuntime(runtimeId, modelId) {
        const rtSel = document.getElementById('top-runtime');
        if (!rtSel || !runtimeId || !hasRuntime(runtimeId)) { return false; }
        rtSel.value = runtimeId;
        setSelection({ runtimeId: runtimeId, modelId: modelId || null });
        loadTopModels(runtimeId, true, modelId || null);
        return true;
    }


    // ---------- context menu (keyboard-accessible) ----------
    const menuState = { items: [], index: -1, trigger: null };

    // ---------- structured console ----------
    const consoleEntries = [];
    let consoleCategory = 'ALL';
    let consolePaused = false;
    let consoleAutoscroll = true;
    let consoleRepeatKey = null;
    let consoleRepeatCount = 0;
    let consoleRepeatElement = null;
    const consolePane = () => document.getElementById('panel-console');
    const CONSOLE_CATEGORIES = ['ALL', 'SYSTEM', 'INFO', 'SUCCESS', 'WARNING', 'ERROR',
        'DEBUG', 'NETWORK', 'HARNESS', 'RUNTIME', 'TOOL', 'TASK', 'INFERENCE', 'EVENT'];

    function init() {
        applyTheme();
        applyDensity();
        wireEnvBadge();
        wireNavigation();
        wireLeftSearch();
        wireBottomTabs();
        wireConsoleControls();
        wireChat();
        initTopbarControls();
        wireInspectorTabs();
        wireNotifications();
        renderView(readSavedView());
        activateSavedNavButton(readSavedView());
        updateInspector();
        applyAuth();
        const build = document.getElementById('frontend-build');
        if (build) { build.textContent = window.EVO_CODE_FRONTEND_BUILD; }
        const sbBuild = document.getElementById('sb-build');
        if (sbBuild) { sbBuild.textContent = window.EVO_CODE_FRONTEND_BUILD; }
        console.log('EVO-Code frontend build ' + window.EVO_CODE_FRONTEND_BUILD
            + ' (' + location.origin + ')');
        probeBackend();
    }

    // ---------- density (comfortable / standard / compact) ----------

    function readDensity() {
        let saved = null;
        try { saved = localStorage.getItem(DENSITY_KEY); } catch (e) { /* ignore */ }
        return DENSITY_MODES.indexOf(saved) >= 0 ? saved : 'standard';
    }

    function applyDensity(mode) {
        const density = DENSITY_MODES.indexOf(mode) >= 0 ? mode : readDensity();
        document.documentElement.setAttribute('data-density', density);
        const btn = document.getElementById('btn-density');
        if (btn) {
            btn.title = 'UI density: ' + density + ' (click to cycle)';
            btn.setAttribute('aria-label', 'UI density: ' + density);
            btn.dataset.density = density;
            btn.onclick = () => cycleDensity();
        }
        return density;
    }

    function cycleDensity() {
        const current = document.documentElement.getAttribute('data-density') || 'standard';
        const next = DENSITY_MODES[(DENSITY_MODES.indexOf(current) + 1) % DENSITY_MODES.length];
        try { localStorage.setItem(DENSITY_KEY, next); } catch (e) { /* ignore */ }
        applyDensity(next);
        logConsole('info', 'UI density: ' + next);
        try {
            document.dispatchEvent(new CustomEvent('evo-code:density-changed',
                { detail: { density: next } }));
        } catch (e) { /* CustomEvent unsupported — non-fatal */ }
        return next;
    }

    function wireEnvBadge() {
        const badge = document.getElementById('env-badge');
        if (!badge) { return; }
        const host = location.hostname || '';
        const local = !host || host === 'localhost' || host === '127.0.0.1'
            || host === '::1';
        badge.textContent = local ? 'LOCAL' : 'REMOTE';
        badge.title = (local ? 'Local workbench' : 'Remote workbench') + ' — ' + location.origin;
    }

    // ---------- connection state model ----------

    function setConnectionState(newState, identity, diagnostic) {
        state.connection = newState;
        state.identity = identity || null;
        state.diagnostic = diagnostic || '';
        const map = {
            DISCONNECTED: ['conn conn-disconnected', 'offline', 'err'],
            CONNECTING: ['conn conn-reconnecting', 'connecting', 'warn'],
            CONNECTED: ['conn conn-connected', 'connected', 'ok'],
            INITIALIZING: ['conn conn-reconnecting', 'initializing', 'warn'],
            READY: ['conn conn-connected', 'ready', 'ok'],
            DEGRADED: ['conn conn-connected', 'degraded', 'warn'],
            ERROR: ['conn conn-disconnected', 'error', 'err']
        };
        const entry = map[newState] || map.DISCONNECTED;
        const el = document.getElementById('connection-status');
        if (el) {
            el.className = entry[0] + ' status-pill ' + entry[2];
            el.innerHTML = '<span class="dot"></span>' + entry[1];
            el.title = diagnostic || newState;
        }
        const sb = document.getElementById('sb-connection');
        if (sb) { sb.textContent = entry[1]; }
        if (identity) {
            const sbApp = document.getElementById('sb-application');
            const sbVer = document.getElementById('sb-version');
            if (sbApp) { sbApp.textContent = identity.application || 'EVO-CODE'; }
            if (sbVer) { sbVer.textContent = 'v' + (identity.version || '—'); }
        }
        renderConnectionBanner();
        updateInspector();
    }

    function renderConnectionBanner() {
        let banner = document.getElementById('conn-banner');
        if (state.connection === 'ERROR' || state.connection === 'DEGRADED') {
            if (!banner) {
                banner = document.createElement('div');
                banner.id = 'conn-banner';
                document.body.insertBefore(banner, document.body.firstChild);
            }
            banner.className = state.connection === 'ERROR'
                ? 'conn-banner conn-banner-error' : 'conn-banner conn-banner-warning';
            banner.textContent = state.diagnostic
                || (state.connection === 'ERROR' ? 'Backend connection failed.'
                    : 'Backend reports degraded readiness.');
        } else if (banner) {
            banner.remove();
        }
    }

    function probeBackend() {
        setConnectionState('CONNECTING', null, '');
        logConsole('network', 'Connecting to ' + EvoCodeApi.base + '…');
        EvoCodeApi.get('/api/v1/health').then((health) => {
            const identity = {
                application: health.application || health.name || '',
                version: health.version || '',
                ready: !!(health.ready),
                status: health.status || '',
                stages: health.stages || {}
            };
            if (identity.application !== 'EVO-CODE') {
                setConnectionState('ERROR', identity,
                    'The endpoint is not an EVO-Code server (it reports: '
                    + (identity.application || 'unrecognized HTTP service')
                    + '). Correct the server URL.');
                logConsole('error', 'Connection failed — the endpoint does not '
                    + 'provide the EVO-Code API.');
                return;
            }
            if (identity.ready) {
                setConnectionState('READY', identity, '');
                logConsole('success', 'EVO-Code backend ready: ' + identity.application
                    + ' ' + identity.version);
                logConsole('info', 'Loading workspaces and runtimes.');
                renderView(state.view);
                refreshTopbarControls();
                // Make the chat immediately discoverable: the first time the backend
                // becomes ready with no tab open, show the Chat tab.
                if (!state.activeTab) {
                    openChat({ title: 'Chat', restoreSession: true });
                }
                return;
            }
            if (identity.status === 'UP') {
                setConnectionState('INITIALIZING', identity,
                    'EVO-Code backend is starting up.');
                logConsole('info', 'EVO-Code backend is starting up (ready=false).');
            } else {
                setConnectionState('DEGRADED', identity,
                    'EVO-Code backend reports degraded readiness.');
                logConsole('warning', 'EVO-Code backend reports degraded readiness: '
                    + identity.status);
            }
        }).catch((e) => {
            let diagnostic;
            if (e.status === 404) {
                diagnostic = 'The endpoint does not provide the EVO-Code API '
                    + '(/api/v1/health is missing). Is this an EVO-Code server?';
            } else if (e.status === 401 || e.status === 403) {
                diagnostic = 'Authentication required — configure the server token.';
            } else {
                diagnostic = 'Unreachable: ' + e.message;
            }
            setConnectionState('ERROR', null, diagnostic);
            reportError('backend connection', e, diagnostic);
        });
    }

    /** User-triggered connection recheck (no automatic retry loop). */
    function recheckConnection() {
        probeBackend();
    }

    function applyAuth() {
        const btn = document.getElementById('btn-auth');
        btn.onclick = () => openModal('auth');
        if (EvoCodeApi.hasToken()) {
            btn.textContent = 'auth ✓';
        }
        const connBtn = document.getElementById('btn-conn');
        connBtn.onclick = () => openModal('connection-details');
    }

    // Theme toggle: EVO design standard light/dark pair. Light is the default
    // (canonical evo-ui/css/evo.css palette); persisted locally per browser.
    function applyTheme(themeOverride) {
        const saved = (function () {
            try { return localStorage.getItem('evo-code.theme'); } catch (e) { return null; }
        })();
        const theme = themeOverride === 'light' || themeOverride === 'dark'
            ? themeOverride
            : (saved === 'light' || saved === 'dark' ? saved : 'light');
        document.documentElement.dataset.theme = theme;
        const btn = document.getElementById('btn-theme');
        if (btn) {
            btn.title = 'Theme: ' + theme + ' (click to toggle)';
            btn.setAttribute('aria-pressed', theme === 'dark' ? 'true' : 'false');
            btn.onclick = () => {
                const next = document.documentElement.dataset.theme === 'dark'
                    ? 'light' : 'dark';
                applyTheme(next);
                try { localStorage.setItem('evo-code.theme', next); } catch (e) { /* ignore */ }
                try {
                    document.dispatchEvent(new CustomEvent('evo-code:theme-changed',
                        { detail: { theme: next } }));
                } catch (e) { /* ignore */ }
            };
        }
        return theme;
    }

    function setConnectionStatus(status, detail) {
        if (status === 'connected') {
            if (state.connection === 'CONNECTING' || state.connection === 'DISCONNECTED') {
                setConnectionState('CONNECTED', null, detail || status);
            }
        } else if (status === 'reconnecting') {
            setConnectionState('CONNECTING', null, detail || status);
        } else if (status === 'disconnected') {
            setConnectionState('ERROR', null, detail || status);
        }
    }

    function readSavedView() {
        let saved = null;
        try { saved = localStorage.getItem('evo-code.left.view'); } catch (e) { /* ignore */ }
        if (saved && document.querySelector('.nav-btn[data-view="' + saved + '"]')) {
            return saved;
        }
        return 'workspace';
    }

    function activateSavedNavButton(view) {
        document.querySelectorAll('.nav-btn').forEach((b) => {
            b.classList.toggle('active', b.dataset.view === view);
        });
    }

    function wireNavigation() {
        document.querySelectorAll('.nav-btn[data-view]').forEach((btn) => {
            btn.onclick = () => {
                document.querySelectorAll('.nav-btn').forEach((b) => b.classList.remove('active'));
                btn.classList.add('active');
                try { localStorage.setItem('evo-code.left.view', btn.dataset.view); } catch (e) { /* ignore */ }
                renderView(btn.dataset.view);
            };
        });
    }

    /** Filters the grouped navigator entries by label/keywords. */
    function wireLeftSearch() {
        const input = document.getElementById('left-search');
        if (!input) { return; }
        const apply = () => {
            const q = (input.value || '').trim().toLowerCase();
            document.querySelectorAll('#left-nav .nav-btn').forEach((btn) => {
                const text = (btn.textContent || '').toLowerCase();
                const keywords = (btn.dataset.keywords || '').toLowerCase();
                const match = !q || text.indexOf(q) >= 0 || keywords.indexOf(q) >= 0;
                btn.classList.toggle('nav-btn-filtered', !match);
            });
            document.querySelectorAll('#left-nav .nav-section').forEach((section) => {
                const visible = Array.prototype.some.call(
                    section.querySelectorAll('.nav-btn'),
                    (btn) => !btn.classList.contains('nav-btn-filtered'));
                section.classList.toggle('nav-section-empty', !visible);
                if (q && visible) { section.open = true; }
            });
        };
        input.addEventListener('input', apply);
        apply();
    }

    function activateBottomTab(panel) {
        const tab = document.querySelector('.bottom-tab[data-panel="' + panel + '"]');
        if (!tab) { return false; }
        document.querySelectorAll('.bottom-tab').forEach((t) => t.classList.remove('active'));
        document.querySelectorAll('.bottom-pane').forEach((p) => p.classList.remove('active'));
        tab.classList.add('active');
        const pane = document.getElementById('panel-' + panel);
        if (pane) { pane.classList.add('active'); }
        try { localStorage.setItem(BOTTOM_TAB_KEY, panel); } catch (e) { /* ignore */ }
        return true;
    }

    function wireBottomTabs() {
        document.querySelectorAll('.bottom-tab').forEach((tab) => {
            tab.onclick = () => activateBottomTab(tab.dataset.panel);
        });
        let saved = null;
        try { saved = localStorage.getItem(BOTTOM_TAB_KEY); } catch (e) { /* ignore */ }
        if (saved === 'events' || saved === 'problems' || saved === 'console') {
            activateBottomTab(saved);
        }
    }

    function wireNotifications() {
        const btn = document.getElementById('btn-notifications');
        if (!btn) { return; }
        btn.onclick = () => {
            activateBottomTab('events');
            try {
                document.dispatchEvent(new CustomEvent('evo-code:show-bottom'));
            } catch (e) { /* ignore */ }
        };
    }

    function wireConsoleControls() {
        const bar = document.getElementById('console-controls');
        if (!bar) {
            return;
        }
        CONSOLE_CATEGORIES.forEach((category) => {
            const chip = document.createElement('button');
            chip.className = 'console-chip console-cat'
                + (category === consoleCategory ? ' active' : '');
            chip.textContent = category;
            chip.onclick = () => {
                consoleCategory = category;
                bar.querySelectorAll('.console-chip').forEach((c) =>
                    c.classList.remove('active'));
                chip.classList.add('active');
                renderConsole();
            };
            bar.appendChild(chip);
        });
        const pause = document.createElement('button');
        pause.className = 'console-chip';
        pause.textContent = 'Pause';
        pause.onclick = () => {
            consolePaused = !consolePaused;
            pause.textContent = consolePaused ? 'Resume' : 'Pause';
        };
        bar.appendChild(pause);
        const autoscroll = document.createElement('button');
        autoscroll.className = 'console-chip active';
        autoscroll.textContent = 'Auto-scroll';
        autoscroll.onclick = () => {
            consoleAutoscroll = !consoleAutoscroll;
            autoscroll.classList.toggle('active', consoleAutoscroll);
        };
        bar.appendChild(autoscroll);
        const clear = document.createElement('button');
        clear.className = 'console-chip';
        clear.textContent = 'Clear';
        clear.title = 'Clear the visible console (entries are kept for export)';
        clear.onclick = () => {
            consolePane().innerHTML = '';
        };
        bar.appendChild(clear);
        const copy = document.createElement('button');
        copy.className = 'console-chip';
        copy.textContent = 'Copy';
        copy.onclick = () => {
            const text = consoleEntries.map((entry) => entry.line).join('\n');
            navigator.clipboard.writeText(text).then(() =>
                logConsole('info', 'Console copied to clipboard'));
        };
        bar.appendChild(copy);
        const exportBtn = document.createElement('button');
        exportBtn.className = 'console-chip';
        exportBtn.textContent = 'Export…';
        exportBtn.onclick = () => {
            const blob = new Blob([consoleEntries.map((entry) => entry.line).join('\n')],
                { type: 'text/plain' });
            const link = document.createElement('a');
            link.href = URL.createObjectURL(blob);
            link.download = 'evo-code-console.txt';
            link.click();
        };
        bar.appendChild(exportBtn);
    }

    function renderConsole() {
        const pane = consolePane();
        if (!pane || consolePaused) {
            return;
        }
        pane.innerHTML = '';
        for (const entry of consoleEntries) {
            if (consoleCategory !== 'ALL' && entry.category !== consoleCategory) {
                continue;
            }
            pane.appendChild(entry.element.cloneNode(true));
        }
        while (pane.children.length > 500) {
            pane.removeChild(pane.firstChild);
        }
        if (consoleAutoscroll) {
            pane.scrollTop = pane.scrollHeight;
        }
    }

    /** Appends one structured console entry. */
    function logConsole(kind, message) {
        const category = normalizeCategory(kind);
        const line = document.createElement('div');
        line.className = 'log-line log-' + category.toLowerCase();
        const ts = document.createElement('span');
        ts.className = 'ts';
        ts.textContent = new Date().toISOString().slice(11, 19) + ' ';
        line.appendChild(ts);
        const tag = document.createElement('span');
        tag.className = 'console-tag console-tag-' + category.toLowerCase();
        tag.textContent = category + ' ';
        line.appendChild(tag);
        line.appendChild(document.createTextNode(message || ''));
        const entry = { category, message: message || '', line: ts.textContent + category
            + ' ' + (message || ''), element: line };
        consoleEntries.push(entry);
        while (consoleEntries.length > 2000) {
            consoleEntries.shift();
        }
        if (category === 'ERROR' || category === 'WARNING') {
            appendBottomLine('panel-problems', category, message || '');
        }
        // error dedup: identical errors within a short window are aggregated
        if (category === 'ERROR') {
            const key = message || '';
            if (key === consoleRepeatKey) {
                consoleRepeatCount++;
                line.appendChild(document.createTextNode('  (×' + consoleRepeatCount
                    + ' — repeated)'));
            } else {
                consoleRepeatKey = key;
                consoleRepeatCount = 1;
            }
        }
        renderConsole();
    }

    function normalizeCategory(kind) {
        const normalized = String(kind || 'info').toUpperCase();
        return CONSOLE_CATEGORIES.indexOf(normalized) >= 0 ? normalized : 'INFO';
    }

    /** Structured, human-readable API failure report (deduplicated). */
    function reportError(context, error, overrideDiagnostic) {
        let status = error && error.status ? 'HTTP ' + error.status : 'n/a';
        let cause;
        if (status === 'HTTP 404' || status === 'HTTP 405') {
            cause = 'client/server API contract mismatch or wrong endpoint '
                + '(is this an EVO-Code server?)';
        } else if (status === 'HTTP 401' || status === 'HTTP 403') {
            cause = 'authentication required';
        } else if (status.startsWith('HTTP 5')) {
            cause = 'backend temporarily unavailable';
        } else {
            cause = 'backend unreachable or request failed';
        }
        const headline = context + ' failed.'
            + (overrideDiagnostic ? ' ' + overrideDiagnostic : '');
        logConsole('error', headline);
        logConsole('debug', '    Server: ' + EvoCodeApi.base);
        logConsole('debug', '    Operation: ' + context);
        logConsole('debug', '    Status: ' + status);
        logConsole('debug', '    Possible cause: ' + cause);
        logConsole('debug', '    Actions: Retry · Connection details · Diagnostics');
        logConsole('debug', '    Detail: ' + (error && error.message ? error.message
            : String(error)));
    }

    function renderView(view) {
        state.view = view;
        const content = document.getElementById('left-content');
        if (view === 'workspace') {
            EvoCodeExplorer.render(content);
        } else if (view === 'sessions') {
            EvoCodeSessions.render(content);
        } else if (view === 'runtimes') {
            EvoCodeRuntimes.renderRuntimes(content);
        } else if (view === 'monitor') {
            EvoCodeMonitor.render(content);
        } else if (view === 'models') {
            EvoCodeRuntimes.renderModels(content);
        } else if (view === 'modelmanager') {
            EvoCodeModelManager.render(content);
        } else if (view === 'tools') {
            EvoCodeTooling.render(content);
        } else if (view === 'activity') {
            renderActivity(content);
        } else if (view === 'eto') {
            EvoCodeEto.render(content);
        }
        refreshTopbarControls();
    }

    /**
     * Opens a NEW chat tab in the main work area. Each chat tab owns its own session,
     * transcript and composer state; existing chat tabs are never reused or overwritten.
     */
    function openChat(options) {
        options = options || {};
        state.chatCounter = (state.chatCounter || 0) + 1;
        const id = 'chat:' + Date.now().toString(36) + ':' + state.chatCounter;
        const title = options.title || ('New chat'
            + (state.chatCounter > 1 ? ' ' + state.chatCounter : ''));
        state.tabs.set(id, {
            title: title,
            keepAlive: true,
            render: () => window.EvoCodeChat.render({
                tabId: id,
                restoreSession: !!options.restoreSession,
                initialSessionId: options.sessionId || ''
            })
        });
        state.activeTab = id;
        renderTabs();
        logConsole('info', 'Opened new chat tab: ' + title);
        return id;
    }

    /** Updates a tab's visible title without re-rendering its live content. */
    function setTabTitle(id, title) {
        const tab = state.tabs.get(id);
        if (!tab || !title) { return; }
        const next = String(title);
        if (tab.title === next) { return; }
        tab.title = next;
        paintTabsBar();
    }

    /** Wires the top-bar Chat button and the left-nav Chat entry (new chat tab). */
    function wireChat() {
        const btn = document.getElementById('btn-chat');
        if (btn) {
            btn.onclick = () => openChat();
            btn.title = 'Open a new chat tab';
        }
        const nav = document.getElementById('nav-chat');
        if (nav) {
            nav.onclick = () => {
                document.querySelectorAll('.nav-btn').forEach((b) => b.classList.remove('active'));
                nav.classList.add('active');
                openChat();
            };
            nav.title = 'Open a new chat tab';
        }
        const placeholder = document.getElementById('placeholder-chat');
        if (placeholder) {
            placeholder.onclick = () => openChat();
        }
    }

    /** Wires the interactive first-row selectors (workspace / runtime / model). */
    function initTopbarControls() {
        const wsSel = document.getElementById('top-workspace');
        const rtSel = document.getElementById('top-runtime');
        const mdSel = document.getElementById('top-model');
        if (!wsSel || !rtSel || !mdSel) { return; }
        wsSel.onchange = () => {
            const ws = (state.workspaces || []).find((w) => w.id === wsSel.value);
            if (ws) { openWorkspace(ws); }
        };
        const repoSel = document.getElementById('top-repository');
        if (repoSel) {
            repoSel.onchange = () => {
                if (repoSel.value === '__add_repository__') {
                    const previousId = state.repository ? state.repository.id : '';
                    browseAndAddRepository(state.workspace ? state.workspace.id : '');
                    if (previousId) { repoSel.value = previousId; }
                    else { refreshRepositorySelector(); }
                    return;
                }
                const repos = (state.workspace && state.workspace.repositories) || [];
                const repo = repos.find((r) => r.id === repoSel.value) || null;
                state.repository = repo;
                if (repo) {
                    logConsole('info', 'Active repository: ' + (repo.name || repo.id));
                } else {
                    logConsole('info', 'No repository selected.');
                }
                updateInspector();
                notifyWorkspaceContext();
            };
        }
        const addRepository = document.getElementById('btn-repository-add');
        if (addRepository) {
            addRepository.onclick = () => openAddRepositoryModal({
                workspaceId: state.workspace ? state.workspace.id : ''
            });
        }
        const newWorkspace = document.getElementById('btn-workspace-new');
        if (newWorkspace) { newWorkspace.onclick = () => openModal('new-workspace'); }
        const openFolder = document.getElementById('btn-workspace-open');
        if (openFolder) { openFolder.onclick = () => openFolderAsWorkspace(); }
        rtSel.onchange = () => {
            const rt = (state.runtimes || []).find((r) => r.id === rtSel.value);
            if (rt && rt.status && rt.status.healthy === false) {
                showProviderProblem(rt.id, rt.status.message || 'runtime reports not running');
            }
            setSelection({ runtimeId: rtSel.value, modelId: null });
            loadTopModels(rtSel.value, true);
        };
        mdSel.onchange = () => {
            const runtimeId = rtSel.value;
            const modelId = mdSel.value;
            if (!runtimeId || !modelId) { return; }
            EvoCodeApi.post('/api/v1/runtimes/' + runtimeId + '/default',
                { modelId: modelId }).catch(() => {});
            setSelection({ runtimeId: runtimeId, modelId: modelId });
            logConsole('info', 'Selected model ' + modelId + ' on runtime ' + runtimeId);
        };
    }

    /** Populates the first-row selectors from the server-authoritative state. */
    function refreshTopbarControls() {
        if (state.connection !== 'READY') { return; }
        const wsSel = document.getElementById('top-workspace');
        const rtSel = document.getElementById('top-runtime');
        if (!wsSel || !rtSel) { return; }
        EvoCodeApi.get('/api/v1/workspaces').then((workspaces) => {
            state.workspaces = workspaces || [];
            wsSel.innerHTML = '';
            if (!state.workspaces.length) {
                wsSel.appendChild(new Option('(no workspaces)', ''));
                refreshRepositorySelector();
                return;
            }
            state.workspaces.forEach((w) => wsSel.appendChild(new Option(w.name, w.id)));
            const savedId = readSavedWorkspaceId();
            const active = state.workspace
                || state.workspaces.find((w) => w.id === savedId)
                || state.workspaces.find((w) => w.id === wsSel.value)
                || state.workspaces[0];
            wsSel.value = active.id;
            if (!state.workspace) { state.workspace = active; }
            refreshRepositorySelector();
        }).catch(() => {});
        EvoCodeApi.get('/api/v1/runtimes').then((runtimes) => {
            state.runtimes = runtimes || [];
            rtSel.innerHTML = '';
            if (!state.runtimes.length) {
                rtSel.appendChild(new Option('(no runtimes)', ''));
                return;
            }
            state.runtimes.forEach((r) => {
                const dot = r.status && r.status.reachable ? ' \u25CF' : '';
                rtSel.appendChild(new Option(r.name + dot, r.id));
            });
            const saved = readSavedSelection();
            const savedRuntime = saved && saved.runtimeId
                ? state.runtimes.find((r) => r.id === saved.runtimeId && r.enabled) : null;
            const serverDefault = state.runtimes.find((r) => r.default)
                || state.runtimes[0];
            // Never start in a known-broken state: if the persisted selection points at
            // a model that already failed (or a runtime that is unreachable), fall back
            // to the configured default runtime + model and let the selection self-heal.
            const savedModelFailed = !!(saved && saved.modelId && savedRuntime
                && modelHealth(saved.runtimeId, saved.modelId));
            const savedRuntimeUnreachable = !!(savedRuntime && savedRuntime.status
                && savedRuntime.status.reachable === false);
            const useSaved = savedRuntime && !savedModelFailed && !savedRuntimeUnreachable;
            const def = useSaved ? savedRuntime : serverDefault;
            rtSel.value = def.id;
            if (useSaved) {
                loadTopModels(def.id, true, saved ? saved.modelId : null);
            } else {
                if (savedRuntime && (savedModelFailed || savedRuntimeUnreachable)) {
                    logConsole('warning', 'Previous selection '
                        + saved.runtimeId + '/' + saved.modelId
                        + ' is unusable; switching to the configured default '
                        + def.id + '.');
                }
                loadTopModels(def.id, true, def.defaultModel || null);
            }
        }).catch(() => {});
    }

    /** Loads the model list for one runtime into the first-row model selector. */
    function loadTopModels(runtimeId, autoSelect, preferredModelId) {
        const mdSel = document.getElementById('top-model');
        const status = document.getElementById('top-runtime-status');
        if (!mdSel) { return; }
        mdSel.innerHTML = '';
        if (!runtimeId) { return; }
        if (status) { status.textContent = 'inference: checking…'; status.className = 'top-status'; }
        return EvoCodeApi.get('/api/v1/runtimes/' + runtimeId + '/models').then((models) => {
            const list = (models || []).filter((m) => m.available !== false);
            list.forEach((m) => {
                const failed = modelHealth(runtimeId, m.id);
                const suffix = (m.loaded ? ' ●' : '') + (failed ? ' ⚠' : '');
                const option = new Option(m.id + suffix, m.id);
                option.title = failed
                    ? 'Last failure: ' + (failed.message || 'inference failed')
                    : (m.loaded ? 'Loaded in the runtime' : '');
                mdSel.appendChild(option);
            });
            if (!list.length) { mdSel.appendChild(new Option('(no models)', '')); }
            const usable = list.filter((m) => !modelHealth(runtimeId, m.id));
            let chosen = null;
            if (preferredModelId && list.some((m) => m.id === preferredModelId)
                && !modelHealth(runtimeId, preferredModelId)) {
                chosen = list.find((m) => m.id === preferredModelId);
            } else if (autoSelect && list.length) {
                chosen = usable.find((m) => m.loaded) || usable[0]
                    || list.find((m) => m.loaded) || list[0];
                if (preferredModelId && chosen && preferredModelId !== chosen.id) {
                    logConsole('warning', 'Model ' + preferredModelId + ' previously '
                        + 'failed on this runtime; selected ' + chosen.id
                        + ' instead. Pick another model in the top bar if needed.');
                }
            }
            if (chosen) { mdSel.value = chosen.id; }
            setSelection({ runtimeId: runtimeId, modelId: list.length ? mdSel.value : null });
            const rt = (state.runtimes || []).find((r) => r.id === runtimeId);
            const healthy = rt && rt.status ? rt.status.healthy !== false : true;
            const selectedHealth = modelHealth(runtimeId, mdSel.value);
            if (status) {
                if (selectedHealth) {
                    status.textContent = 'inference: model failed';
                    status.className = 'top-status warn';
                    status.title = selectedHealth.message || 'inference failed';
                } else if (healthy) {
                    status.textContent = 'inference ready · ' + list.length + ' model(s)';
                    status.className = 'top-status ok';
                    status.title = 'Selected runtime is reachable and models are available';
                } else {
                    status.textContent = 'inference: runtime not running';
                    status.className = 'top-status warn';
                    status.title = (rt && rt.status && rt.status.message) || 'runtime reports not running';
                }
            }
        }).catch((e) => {
            mdSel.appendChild(new Option('(models unavailable)', ''));
            if (status) { status.textContent = 'inference: unreachable'; status.className = 'top-status err'; }
            logConsole('error', 'Model discovery failed for runtime ' + runtimeId
                + ': ' + (e.message || e));
            showProviderProblem(runtimeId, e.message || String(e));
        });
    }

    /** Explains why a selected runtime is unusable and offers retry / settings. */
    function showProviderProblem(runtimeId, message) {
        const runtime = (state.runtimes || []).find((r) => r.id === runtimeId);
        openModal('provider-problem', {
            name: runtime ? runtime.name : runtimeId,
            endpoint: runtime ? runtime.endpoint : '',
            message: message || 'no response',
            runtimeId: runtimeId
        });
    }

    /** Populates the repository selector from the active workspace's repositories. */
    function refreshRepositorySelector() {
        const sel = document.getElementById('top-repository');
        if (!sel) { return; }
        const repos = (state.workspace && state.workspace.repositories) || [];
        sel.innerHTML = '';
        if (!repos.length) {
            const add = new Option('＋ Browse & add repository…', '__add_repository__');
            add.title = 'Browse for a project folder and add it as a repository to the active workspace';
            sel.appendChild(add);
            sel.title = 'No repositories in this workspace — choose Add repository… '
                + 'or the + button to connect a project folder';
            state.repository = null;
            updateInspector();
            notifyWorkspaceContext();
            return;
        }
        repos.forEach((repo) => {
            const option = new Option(repo.name || repo.id, repo.id);
            option.title = repo.localPath || repo.id;
            sel.appendChild(option);
        });
        const addOption = new Option('＋ Browse & add repository…', '__add_repository__');
        addOption.title = 'Browse for another project folder and add it to this workspace';
        sel.appendChild(addOption);
        sel.title = 'Repository in the active workspace';
        const previous = state.repository
            && repos.find((r) => r.id === state.repository.id);
        const chosen = previous || repos[0];
        sel.value = chosen.id;
        state.repository = chosen;
        updateInspector();
        notifyWorkspaceContext();
    }

    /** Selects a repository in the active workspace (used by chat setup and modals). */
    function selectRepositoryById(id) {
        if (!id) { return; }
        const repos = (state.workspace && state.workspace.repositories) || [];
        const repo = repos.find((r) => r.id === id || r.name === id);
        if (!repo) { return; }
        state.repository = repo;
        const sel = document.getElementById('top-repository');
        if (sel) { sel.value = repo.id; }
        updateInspector();
        notifyWorkspaceContext();
        logConsole('info', 'Active repository: ' + (repo.name || repo.id));
    }

    /** Opens the Add repository dialog for the given (or active) workspace. */
    function openAddRepositoryModal(payload) {
        const data = payload || {};
        if (!data.workspaceId && state.workspace) {
            data.workspaceId = state.workspace.id;
        }
        openModal('add-repository', data);
    }

    /**
     * Repository-combo quick add: browse for a project folder first, then open the
     * Add repository dialog prefilled with that folder and a derived name.
     */
    function browseAndAddRepository(workspaceId) {
        const ws = (state.workspaces || []).find((w) => w.id === workspaceId)
            || state.workspace || null;
        if (!ws) {
            openModal('new-workspace');
            return;
        }
        const initial = ws.rootPath || '';
        const openPrefilled = (selected) => {
            if (!selected) { return; }
            openAddRepositoryModal({
                workspaceId: ws.id,
                prefillPath: selected,
                prefillName: folderName(selected),
                focusSubmit: true
            });
        };
        const nav = window.EvoCodeNav;
        if (nav && typeof nav.hasFolderBridge === 'function' && nav.hasFolderBridge()) {
            const selected = nav.pickFolder(initial);
            openPrefilled(selected);
            return;
        }
        openModal('folder-browser', {
            initialPath: initial,
            onSelect: openPrefilled
        });
    }

    /** Updates the tabbed context inspector from the live application state. */
    function updateInspector() {
        const context = document.getElementById('right-content');
        if (context) {
            const ws = state.workspace;
            const repo = state.repository;
            const repoCount = ws && ws.repositories ? ws.repositories.length : 0;
            const activeTab = state.activeTab ? state.tabs.get(state.activeTab) : null;
            const row = (label, value) => '<div class="kv-row"><span class="kv-key">'
                + escapeHtml(label) + '</span><span class="kv-val">'
                + escapeHtml(value == null || value === '' ? '—' : String(value))
                + '</span></div>';
            let html = '<div class="inspector-section">'
                + '<div class="inspector-section-title">Workspace</div>'
                + '<div class="inspector-kv">'
                + row('Name', ws ? (ws.name || ws.id) : '(none)')
                + row('Workspace ID', ws ? ws.id : '—')
                + row('Root', ws && ws.rootPath ? ws.rootPath : '—')
                + row('Repositories', repoCount ? String(repoCount) : '0')
                + '</div></div>';
            html += '<div class="inspector-section">'
                + '<div class="inspector-section-title">Repository</div>'
                + '<div class="inspector-kv">'
                + row('Name', repo ? (repo.name || repo.id) : '(none)')
                + row('Branch', repo ? (repo.branch || '—') : '—')
                + row('Path', repo ? (repo.localPath || '—') : '—')
                + row('Policy', repo ? (repo.accessPolicy || '—') : '—')
                + '</div></div>';
            html += '<div class="inspector-section">'
                + '<div class="inspector-section-title">Inference</div>'
                + '<div class="inspector-kv">'
                + row('View', state.view || '—')
                + row('Runtime', state.selection.runtimeId || '—')
                + row('Model', state.selection.modelId || '—')
                + row('Session', state.session ? (state.session.title || state.session.id) : 'none')
                + row('Active tab', activeTab ? activeTab.title : 'none')
                + '</div></div>';
            const chips = '<div class="inspector-chip-row">'
                + '<span class="badge ' + (state.connection === 'READY' ? 'ok' : 'warn') + '">'
                + escapeHtml(state.connection) + '</span>'
                + (ws ? '<span class="badge muted">' + repoCount + ' repos</span>' : '')
                + '</div>';
            context.innerHTML = html + '<div class="inspector-section">'
                + '<div class="inspector-section-title">Status</div>' + chips + '</div>';
        }
        const sessionPane = document.querySelector('#inspector-session .panel-scroll');
        if (sessionPane) {
            const session = state.session;
            if (!session) {
                sessionPane.innerHTML = '<div class="empty-note">No active session.</div>';
            } else {
                const row = (label, value) => '<div class="kv-row"><span class="kv-key">'
                    + escapeHtml(label) + '</span><span class="kv-val">'
                    + escapeHtml(value == null || value === '' ? '—' : String(value))
                    + '</span></div>';
                sessionPane.innerHTML = '<div class="inspector-section">'
                    + '<div class="inspector-section-title">Active session</div>'
                    + '<div class="inspector-kv">'
                    + row('Title', session.title || session.id)
                    + row('Session ID', session.id)
                    + row('State', session.state || '—')
                    + row('Workspace', session.workspaceId || (state.workspace ? state.workspace.id : '—'))
                    + row('Runtime', session.providerId || state.selection.runtimeId || '—')
                    + row('Model', session.modelId || state.selection.modelId || '—')
                    + '</div></div>';
            }
        }
        const diagnosticsPane = document.querySelector('#inspector-diagnostics .panel-scroll');
        if (diagnosticsPane) {
            const identity = state.identity;
            const row = (label, value) => '<div class="kv-row"><span class="kv-key">'
                + escapeHtml(label) + '</span><span class="kv-val">'
                + escapeHtml(value == null || value === '' ? '—' : String(value))
                + '</span></div>';
            diagnosticsPane.innerHTML = '<div class="inspector-section">'
                + '<div class="inspector-section-title">Connection</div>'
                + '<div class="inspector-kv">'
                + row('State', state.connection)
                + row('Endpoint', EvoCodeApi.base)
                + row('Diagnostic', state.diagnostic || '(none)')
                + row('Backend', identity ? (identity.application || '—')
                    + (identity.version ? ' ' + identity.version : '') : '—')
                + row('Health', identity ? (identity.status || '—')
                    + (identity.ready ? ' (ready)' : '') : '—')
                + row('Frontend', window.EVO_CODE_FRONTEND_BUILD || '—')
                + '</div></div>';
        }
    }

    function wireInspectorTabs() {
        const tabs = document.querySelectorAll('.inspector-tab');
        if (!tabs.length) { return; }
        const select = (name) => {
            tabs.forEach((tab) => {
                const active = tab.dataset.rtab === name;
                tab.classList.toggle('active', active);
                tab.setAttribute('aria-selected', active ? 'true' : 'false');
            });
            document.querySelectorAll('.inspector-pane').forEach((pane) => {
                pane.classList.toggle('active',
                    pane.id === 'inspector-' + name);
            });
            try { localStorage.setItem(INSPECTOR_TAB_KEY, name); } catch (e) { /* ignore */ }
        };
        tabs.forEach((tab) => {
            tab.onclick = () => select(tab.dataset.rtab);
        });
        let saved = null;
        try { saved = localStorage.getItem(INSPECTOR_TAB_KEY); } catch (e) { /* ignore */ }
        if (saved === 'context' || saved === 'session' || saved === 'diagnostics') {
            select(saved);
        }
    }

    function renderActivity(container) {
        container.innerHTML = '';
        const head = document.createElement('div');
        head.className = 'section-title';
        head.textContent = 'Tool activity (live)';
        container.appendChild(head);
        const list = document.createElement('div');
        list.id = 'activity-list';
        list.className = 'flow';
        list.style.padding = '8px';
        container.appendChild(list);
        const note = document.createElement('div');
        note.className = 'empty-note';
        note.textContent = 'Tool calls appear here as they execute.';
        list.appendChild(note);
    }

    function appendActivity(toolCall) {
        const list = document.getElementById('activity-list');
        if (!list) {
            return;
        }
        const empty = list.querySelector('.empty-note');
        if (empty) {
            empty.remove();
        }
        const card = document.createElement('div');
        card.className = 'tool-call' + (toolCall.errorMessage ? ' failed' : '');
        const head = document.createElement('div');
        head.className = 'tool-call-head';
        head.innerHTML = '<span class="name">' + escapeHtml(toolCall.toolName) + '</span>'
            + '<span class="badge">' + toolCall.state + '</span>'
            + '<span class="meta">' + (toolCall.startedAt || '').slice(11, 19) + '</span>';
        card.appendChild(head);
        const body = document.createElement('div');
        body.className = 'tool-call-body';
        if (toolCall.errorMessage) {
            const error = document.createElement('div');
            error.className = 'log-error';
            error.textContent = toolCall.errorMessage;
            body.appendChild(error);
        }
        head.onclick = () => card.classList.toggle('open');
        list.insertBefore(card, list.firstChild);
        if (list.children.length > 100) {
            list.removeChild(list.lastChild);
        }
    }

    function openWorkspace(workspace, options) {
        if (!workspace) { return; }
        options = options || {};
        state.workspace = workspace;
        saveWorkspaceId(workspace.id);
        const wsSel = document.getElementById('top-workspace');
        if (wsSel) { wsSel.value = workspace.id; }
        refreshRepositorySelector();
        updateInspector();
        if (!workspace.rootPath || !String(workspace.rootPath).trim()) {
            logConsole('warning', 'Workspace "' + (workspace.name || workspace.id)
                + '" has no root folder; choose one to browse it.');
            openModal('set-workspace-root', { workspace: workspace });
            return;
        }
        if (options.openTab !== false) {
            // Show the workspace contents in the main work area so switching the
            // workspace has a visible, useful effect (the explorer remains on the left).
            openTab('workspace:' + workspace.id, 'Workspace — '
                + (workspace.name || workspace.id),
                () => EvoCodeExplorer.renderFileTree(workspace));
        }
        logConsole('info', 'Active workspace: ' + (workspace.name || workspace.id));
    }

    /**
     * Re-fetches workspaces, updates the topbar selectors and optionally selects a
     * workspace/repository (used after adding repositories/workspaces).
     */
    function refreshWorkspaces(preferredWorkspaceId, preferredRepositoryId) {
        return EvoCodeApi.get('/api/v1/workspaces').then((workspaces) => {
            state.workspaces = workspaces || [];
            let target = null;
            if (preferredWorkspaceId) {
                target = state.workspaces.find((w) => w.id === preferredWorkspaceId) || null;
            }
            if (!target && state.workspace) {
                target = state.workspaces.find((w) => w.id === state.workspace.id) || null;
            }
            if (!target) { target = state.workspaces[0] || null; }
            state.workspace = target;
            const wsSel = document.getElementById('top-workspace');
            if (wsSel) {
                wsSel.innerHTML = '';
                if (!state.workspaces.length) {
                    wsSel.appendChild(new Option('(no workspaces)', ''));
                } else {
                    state.workspaces.forEach((w) =>
                        wsSel.appendChild(new Option(w.name, w.id)));
                    if (target) { wsSel.value = target.id; }
                }
            }
            if (target) { saveWorkspaceId(target.id); } else { saveWorkspaceId(''); }
            if (preferredRepositoryId && target) {
                const repo = (target.repositories || []).find((r) =>
                    r.id === preferredRepositoryId || r.name === preferredRepositoryId);
                if (repo) { state.repository = repo; }
            }
            refreshRepositorySelector();
            updateInspector();
            notifyWorkspaceContext();
            return target;
        });
    }

    /** Last path segment of a filesystem path (local helper, no dependencies). */
    function folderName(path) {
        const parts = String(path || '').split(/[\\/]+/).filter(Boolean);
        return parts.length ? parts[parts.length - 1] : 'workspace';
    }

    /**
     * Selects a workspace by id (used by the Settings page "Use" action through
     * the embedded bridge). Opens its file tree like the top-bar selector.
     */
    function selectWorkspaceById(id, options) {
        if (!id) { return; }
        const workspace = (state.workspaces || []).find((w) => w.id === id);
        if (workspace) {
            openWorkspace(workspace, options || {});
        } else {
            saveWorkspaceId(id);
            refreshTopbarControls();
        }
    }

    /**
     * Opens a native folder chooser (embedded EVO-Code desktop app) and creates a
     * workspace whose root is the selected folder. In an external browser the
     * bridge is unavailable, so the create-workspace dialog is shown instead.
     */
    async function openFolderAsWorkspace() {
        const nav = window.EvoCodeNav;
        if (!nav || !nav.hasFolderBridge()) {
            openModal('folder-browser', {
                initialPath: '',
                onSelect: async (selected) => {
                    const name = folderName(selected);
                    try {
                        const created = await EvoCodeApi.post('/api/v1/workspaces', {
                            name: name,
                            rootPath: selected
                        });
                        saveWorkspaceId(created.id);
                        state.workspace = created;
                        logConsole('success', 'workspace created from folder: '
                            + created.id);
                        refreshTopbarControls();
                        renderView('workspace');
                        openWorkspace(created);
                    } catch (e) {
                        reportError('open folder as workspace', e);
                    }
                }
            });
            return;
        }
        const selected = nav.pickFolder('');
        if (!selected) { return; }
        const name = folderName(selected);
        try {
            const created = await EvoCodeApi.post('/api/v1/workspaces', {
                name: name,
                rootPath: selected
            });
            saveWorkspaceId(created.id);
            state.workspace = created;
            logConsole('success', 'workspace created from folder: ' + created.id);
            refreshTopbarControls();
            renderView('workspace');
            openWorkspace(created);
        } catch (e) {
            reportError('open folder as workspace', e);
        }
    }

    function openSession(session) {
        state.session = session;
        state.activeSession = session;
        const label = session.title || session.id;
        const sb = document.getElementById('sb-session');
        if (sb) { sb.textContent = label; }
        const topSession = document.getElementById('top-session');
        if (topSession) { topSession.textContent = label; topSession.title = label; }
        updateInspector();
        setConnectionStatus('reconnecting', 'connecting to session');
        EvoCodeSse.connect(session.id, onSessionEvent, setConnectionStatus);
        openTab('session:' + session.id, 'Session — ' + (session.title || session.id),
            () => EvoCodeSessions.renderDetail(session));
    }

    function onSessionEvent(type, dataJson) {
        logEvent(type, dataJson);
        let data = {};
        try {
            data = JSON.parse(dataJson);
        } catch (e) { /* opaque payload */ }
        if (type === 'SESSION_STATE_CHANGED') {
            refreshSessionDetail();
        } else if (type === 'MESSAGE_APPENDED') {
            refreshSessionMessages();
        } else if (type === 'TOOL_CALL_COMPLETED') {
            if (state.session && data.callId) {
                refreshSessionMessages();
            }
        }
        // Notify shell widgets (e.g. the diff workspace) so they can refresh their
        // server-authoritative view in lockstep with AI activity.
        try {
            document.dispatchEvent(new CustomEvent('evo-code:session-activity', {
                detail: { sessionId: state.session ? state.session.id : null, type: type }
            }));
        } catch (e) { /* CustomEvent unsupported — non-fatal */ }
    }

    function refreshSessionDetail() {
        if (!state.session) {
            return;
        }
        EvoCodeApi.get('/api/v1/sessions/' + state.session.id).then((fresh) => {
            state.session = fresh;
            state.activeSession = fresh;
            const tab = state.tabs.get('session:' + fresh.id);
            if (tab && state.activeTab === 'session:' + fresh.id) {
                renderTab('session:' + fresh.id);
            }
        }).catch(() => { /* session may be gone */ });
    }

    function refreshSessionMessages() {
        if (!state.session) {
            return;
        }
        const container = document.getElementById('session-messages-' + state.session.id);
        if (!container) {
            return;
        }
        EvoCodeApi.get('/api/v1/sessions/' + state.session.id + '/messages').then((messages) => {
            container.innerHTML = '';
            for (const message of messages) {
                EvoCodeSessions.appendMessage(container, message);
            }
        }).catch(() => { /* best effort */ });
    }

    function onToolResult(toolName, response) {
        const call = response.toolCall || {};
        logConsole('tool', toolName + ' → ' + (call.state || '?'));
        appendActivity(call);
        const result = response.result;
        if (result && !result.success) {
            logConsole('error', toolName + ': ' + (result.error || 'failed'));
            return;
        }
        logConsole('success', toolName + ' executed');
        openTab('tool:' + toolName + ':' + Date.now(), 'Result — ' + toolName,
            () => renderToolResult(toolName, response));
    }

    function renderToolResult(toolName, response) {
        const container = document.createElement('div');
        container.className = 'flow';
        const head = document.createElement('div');
        head.className = 'section-title';
        head.textContent = toolName + ' — structured result';
        container.appendChild(head);
        const pre = document.createElement('pre');
        pre.className = 'result';
        pre.textContent = JSON.stringify(response.result, null, 2);
        container.appendChild(pre);
        const rawHead = document.createElement('div');
        rawHead.className = 'section-title';
        rawHead.textContent = 'Raw output';
        container.appendChild(rawHead);
        const raw = document.createElement('pre');
        raw.className = 'result';
        raw.textContent = response.output || '';
        container.appendChild(raw);
        return container;
    }

    /** Appends one structured line to the Events / Problems bottom panes. */
    function appendBottomLine(panelId, category, message) {
        const pane = document.getElementById(panelId);
        if (!pane) { return; }
        const line = document.createElement('div');
        line.className = 'log-line log-' + String(category || 'info').toLowerCase();
        const ts = document.createElement('span');
        ts.className = 'ts';
        ts.textContent = new Date().toISOString().slice(11, 19) + ' ';
        line.appendChild(ts);
        const tag = document.createElement('span');
        tag.className = 'console-tag console-tag-'
            + String(category || 'info').toLowerCase() + ' ';
        tag.textContent = String(category || 'INFO') + ' ';
        line.appendChild(tag);
        line.appendChild(document.createTextNode(message || ''));
        pane.appendChild(line);
        while (pane.children.length > 400) {
            pane.removeChild(pane.firstChild);
        }
    }

    function logEvent(type, dataJson) {
        const summary = type + ' ' + (dataJson || '{}');
        logConsole('event', summary);
        appendBottomLine('panel-events', 'event', summary);
    }

    function openTab(id, title, render, options) {
        options = options || {};
        if (!state.tabs.has(id)) {
            state.tabs.set(id, { title, render, keepAlive: !!options.keepAlive });
        } else {
            state.tabs.get(id).title = title;
        }
        state.activeTab = id;
        renderTabs();
    }

    function closeTab(id) {
        const tab = state.tabs.get(id);
        if (tab) {
            try {
                if (tab.node && typeof tab.node._destroy === 'function') {
                    tab.node._destroy();
                }
                if (typeof tab.onClose === 'function') { tab.onClose(); }
                if (tab.node && tab.node.parentNode) {
                    tab.node.parentNode.removeChild(tab.node);
                }
            } catch (e) { /* cleanup must not block closing */ }
        }
        state.tabs.delete(id);
        if (state.activeTab === id) {
            state.activeTab = state.tabs.size > 0
                ? state.tabs.keys().next().value : null;
        }
        renderTabs();
    }

    function paintTabsBar() {
        const bar = document.getElementById('tabs-bar');
        if (!bar) { return; }
        bar.innerHTML = '';
        for (const [id, tab] of state.tabs) {
            const el = document.createElement('div');
            el.className = 'tab' + (id === state.activeTab ? ' active' : '');
            el.title = tab.title || '';
            const label = document.createElement('span');
            label.textContent = tab.title;
            el.appendChild(label);
            const close = document.createElement('span');
            close.className = 'tab-close';
            close.textContent = '✕';
            close.onclick = (event) => {
                event.stopPropagation();
                closeTab(id);
            };
            el.appendChild(close);
            el.onclick = () => {
                state.activeTab = id;
                renderTabs();
            };
            bar.appendChild(el);
        }
        const newTab = document.createElement('button');
        newTab.type = 'button';
        newTab.className = 'tab-new';
        newTab.title = 'New chat tab';
        newTab.setAttribute('aria-label', 'New chat tab');
        newTab.textContent = '＋';
        newTab.onclick = () => openChat();
        bar.appendChild(newTab);
    }

    function renderTabs() {
        paintTabsBar();
        renderTab(state.activeTab);
        updateInspector();
    }

    function renderTab(id) {
        const content = document.getElementById('tab-content');
        const tab = state.tabs.get(id);
        if (!tab) {
            content.innerHTML = '<div class="placeholder"><div class="placeholder-text">'
                + 'No tab open.</div></div>';
            return;
        }
        if (tab.keepAlive && tab.node) {
            content.innerHTML = '';
            content.appendChild(tab.node);
            return;
        }
        content.innerHTML = '';
        const appendRendered = (rendered) => {
            if (!(rendered instanceof Node)) { return; }
            if (tab.keepAlive) { tab.node = rendered; }
            if (state.tabs.get(id) === tab && state.activeTab === id) {
                content.innerHTML = '';
                content.appendChild(rendered);
            }
        };
        const rendered = tab.render();
        if (rendered && typeof rendered.then === 'function') {
            Promise.resolve(rendered).then(appendRendered);
        } else {
            appendRendered(rendered);
        }
    }

    /**
     * Shared multi-selection controller for tree/list rows. Rows opt in with
     * data-select-key + class selectable. Ctrl/Cmd toggles, Shift selects a visible
     * range, plain click selects one; context-menu on an already-selected row keeps
     * the whole selection so bulk actions operate on every selected item.
     */
    function createMultiSelection(options) {
        options = options || {};
        const rowSelector = options.rowSelector || '.selectable';
        const selected = new Set();
        let anchorKey = null;
        let container = null;

        function rows() {
            return container ? Array.from(container.querySelectorAll(rowSelector)) : [];
        }

        function keyOf(row) {
            return row && row.getAttribute
                ? String(row.getAttribute('data-select-key') || '') : '';
        }

        function keysInOrder() {
            return rows().map(keyOf).filter(Boolean);
        }

        function refresh() {
            rows().forEach((row) => {
                const key = keyOf(row);
                const active = selected.has(key);
                row.classList.toggle('selected', active);
                row.setAttribute('aria-selected', active ? 'true' : 'false');
            });
        }

        function selectedKeys() {
            const visible = keysInOrder().filter((key) => selected.has(key));
            return visible.length ? visible : Array.from(selected);
        }

        function notify() {
            if (typeof options.onChange === 'function') {
                try { options.onChange(selectedKeys()); } catch (e) { /* isolated */ }
            }
        }

        function setContainer(el) {
            container = el || null;
            refresh();
        }

        function selectOnly(key) {
            selected.clear();
            selected.add(String(key));
            anchorKey = String(key);
            refresh();
            notify();
        }

        function clear() {
            selected.clear();
            anchorKey = null;
            refresh();
            notify();
        }

        function retain(keys) {
            const allowed = new Set((keys || []).map((key) => String(key)));
            Array.from(selected).forEach((key) => {
                if (!allowed.has(key)) { selected.delete(key); }
            });
            if (anchorKey && !allowed.has(anchorKey)) { anchorKey = null; }
            refresh();
        }

        function click(event, key) {
            key = String(key);
            const ordered = keysInOrder();
            if (ordered.indexOf(key) < 0) { ordered.push(key); }
            const modified = !!(event && (event.ctrlKey || event.metaKey || event.shiftKey));
            if (event && event.shiftKey && anchorKey
                    && ordered.indexOf(anchorKey) >= 0) {
                const a = ordered.indexOf(anchorKey);
                const b = ordered.indexOf(key);
                const from = Math.min(a, b);
                const to = Math.max(a, b);
                if (!(event.ctrlKey || event.metaKey)) { selected.clear(); }
                for (let i = from; i <= to; i++) { selected.add(ordered[i]); }
            } else if (event && (event.ctrlKey || event.metaKey)) {
                if (selected.has(key)) { selected.delete(key); } else { selected.add(key); }
                anchorKey = key;
            } else {
                selected.clear();
                selected.add(key);
                anchorKey = key;
            }
            refresh();
            notify();
            return { multi: modified, keys: selectedKeys() };
        }

        function context(event, key) {
            key = String(key);
            if (!selected.has(key)) {
                selectOnly(key);
            }
            return selectedKeys();
        }

        return {
            setContainer: setContainer,
            click: click,
            context: context,
            clear: clear,
            retain: retain,
            selectOnly: selectOnly,
            selectedKeys: selectedKeys,
            refresh: refresh
        };
    }

    function showContextMenu(event, items) {
        const menu = document.getElementById('context-menu');
        menu.innerHTML = '';
        menu.setAttribute('role', 'menu');
        menuState.items = [];
        items.forEach((item) => {
            if (item === '-') {
                const sep = document.createElement('div');
                sep.className = 'menu-sep';
                sep.setAttribute('role', 'separator');
                menu.appendChild(sep);
                return;
            }
            const el = document.createElement('div');
            el.className = 'menu-item' + (item.danger ? ' danger' : '');
            el.textContent = item.label;
            el.setAttribute('role', 'menuitem');
            el.setAttribute('tabindex', '-1');
            el.onclick = () => {
                hideContextMenu();
                item.action();
            };
            menu.appendChild(el);
            menuState.items.push(el);
        });
        menu.classList.remove('hidden');
        menu.style.left = Math.min(event.clientX, window.innerWidth - 220) + 'px';
        menu.style.top = Math.min(event.clientY, window.innerHeight - 200) + 'px';
        event.preventDefault();
        menuState.index = menuState.items.length > 0 ? 0 : -1;
        menuState.trigger = event.target && typeof event.target.focus === 'function'
            ? event.target : null;
        if (menuState.index >= 0) {
            focusMenuItem(menuState.index);
        }
    }

    function hideContextMenu() {
        const menu = document.getElementById('context-menu');
        menu.classList.add('hidden');
        menu.removeAttribute('role');
        menuState.items.forEach((item) => item.classList.remove('focused'));
        menuState.items = [];
        menuState.index = -1;
        menuState.trigger = null;
    }

    function focusMenuItem(index) {
        const item = menuState.items[index];
        if (!item) {
            return;
        }
        menuState.items.forEach((candidate) => candidate.classList.remove('focused'));
        menuState.index = index;
        item.classList.add('focused');
        item.focus();
    }

    function moveMenuFocus(delta) {
        if (menuState.items.length === 0) {
            return;
        }
        const next = (menuState.index + delta + menuState.items.length)
            % menuState.items.length;
        focusMenuItem(next);
    }

    document.addEventListener('click', hideContextMenu);

    document.addEventListener('keydown', (event) => {
        if (menuState.items.length === 0) {
            return;
        }
        if (event.key === 'ArrowDown') {
            event.preventDefault();
            moveMenuFocus(1);
        } else if (event.key === 'ArrowUp') {
            event.preventDefault();
            moveMenuFocus(-1);
        } else if (event.key === 'Enter') {
            event.preventDefault();
            const item = menuState.items[menuState.index];
            if (item) {
                item.onclick();
            }
        } else if (event.key === 'Escape') {
            event.preventDefault();
            const trigger = menuState.trigger;
            hideContextMenu();
            if (trigger) {
                trigger.focus();
            }
        }
    });

    // ---------- modals ----------

    function openModal(kind, payload) {
        const root = document.getElementById('modal-root');
        const overlay = document.createElement('div');
        overlay.className = 'overlay';
        const modal = document.createElement('div');
        modal.className = 'modal';
        overlay.appendChild(modal);
        overlay.onclick = (event) => {
            if (event.target === overlay) {
                overlay.remove();
            }
        };
        root.appendChild(overlay);
        buildModal(kind, modal, overlay, payload);
    }

    function buildModal(kind, modal, overlay, payload) {
        if (kind === 'provider-problem') {
            modalTitle(modal, 'Runtime not ready', overlay);
            const body = modalBody(modal);
            const info = document.createElement('div');
            info.className = 'provider-problem';
            info.innerHTML = '<p><strong>' + escapeHtml(payload.name || '')
                + '</strong>' + (payload.endpoint ? ' &middot; <code>'
                    + escapeHtml(payload.endpoint) + '</code>' : '') + '</p>'
                + '<p class="why"><strong>Why:</strong> ' + escapeHtml(payload.message || 'no response')
                + '</p>'
                + '<p class="hint">The provider may not be started, may have no model loaded, '
                + 'or may be unreachable. Start it (for example launch ENR or Ollama and load a '
                + 'model), then Retry. You can also choose another runtime in the top bar, or '
                + 'open Settings to review the runtime configuration.</p>';
            body.appendChild(info);
            modalActions(modal, [{
                label: 'Retry', primary: true,
                action: () => { overlay.remove(); loadTopModels(payload.runtimeId, true); }
            }, {
                label: 'Open Settings',
                action: () => { overlay.remove(); window.location.href = 'settings.html'; }
            }, {
                label: 'Close',
                action: () => overlay.remove()
            }]);
            return;
        }
        if (kind === 'auth') {
            modalTitle(modal, 'Server token', overlay);
            const body = modalBody(modal);
            const field = document.createElement('div');
            field.className = 'field';
            field.innerHTML = '<label>Bearer token (leave empty for development mode)</label>'
                + '<input type="password" id="auth-token" placeholder="token">';
            body.appendChild(field);
            modalActions(modal, [{
                label: 'Apply', primary: true,
                action: () => {
                    EvoCodeApi.setToken(document.getElementById('auth-token').value || null);
                    document.getElementById('btn-auth').textContent = EvoCodeApi.hasToken() ? 'auth ✓' : 'auth';
                    overlay.remove();
                    probeBackend();
                }
            }]);
            return;
        }
        if (kind === 'folder-browser') {
            buildFolderBrowser(modal, overlay, payload || {});
            return;
        }
        if (kind === 'edit-workspace') {
            buildEditWorkspace(modal, overlay, payload || {});
            return;
        }
        if (kind === 'add-repository') {
            buildAddRepository(modal, overlay, payload || {});
            return;
        }
        if (kind === 'remove-workspace') {
            buildRemoveWorkspace(modal, overlay, payload || {});
            return;
        }
        if (kind === 'remove-repository') {
            buildRemoveRepository(modal, overlay, payload || {});
            return;
        }
        if (kind === 'set-workspace-root') {
            buildSetWorkspaceRoot(modal, overlay, payload || {});
            return;
        }
        if (kind === 'new-workspace') {
            const wsPayload = payload || {};
            modalTitle(modal, 'Create workspace', overlay);
            const body = modalBody(modal);
            body.appendChild(field('Name', 'ws-name'));
            const rootField = document.createElement('div');
            rootField.className = 'field';
            rootField.innerHTML = '<label>Root folder (server path)</label>';
            const rootRow = document.createElement('div');
            rootRow.className = 'field-row';
            const rootInput = document.createElement('input');
            rootInput.type = 'text';
            rootInput.id = 'ws-root';
            const browse = document.createElement('button');
            browse.className = 'btn btn-small';
            browse.textContent = 'Browse…';
            browse.title = 'Choose a folder on the machine running EVO-Code';
            browse.onclick = () => {
                const nav = window.EvoCodeNav;
                if (nav && nav.hasFolderBridge()) {
                    const selected = nav.pickFolder(rootInput.value);
                    if (!selected) { return; }
                    rootInput.value = selected;
                    const nameInput = document.getElementById('ws-name');
                    if (nameInput && !nameInput.value.trim()) {
                        nameInput.value = folderName(selected);
                    }
                    return;
                }
                openModal('folder-browser', {
                    initialPath: rootInput.value.trim(),
                    onSelect: (selected) => {
                        rootInput.value = selected;
                        const nameInput = document.getElementById('ws-name');
                        if (nameInput && !nameInput.value.trim()) {
                            nameInput.value = folderName(selected);
                        }
                    }
                });
            };
            rootRow.appendChild(rootInput);
            rootRow.appendChild(browse);
            rootField.appendChild(rootRow);
            body.appendChild(rootField);
            body.appendChild(field('Repository name (optional)', 'ws-repo'));
            const hint = document.createElement('div');
            hint.className = 'muted';
            hint.textContent = 'Root folder is required. Use Browse… to choose (or create) '
                + 'a folder on the server. Enter a repository name to connect the folder '
                + 'as a project repository immediately, or leave it empty and use '
                + '+ Add repository later. A session needs a workspace and repository '
                + 'to see project files.';
            body.appendChild(hint);
            const createError = document.createElement('div');
            createError.className = 'muted';
            createError.style.color = 'var(--err)';
            body.appendChild(createError);
            modalActions(modal, [{
                label: 'Create', primary: true,
                action: async () => {
                    const nameInput = document.getElementById('ws-name');
                    const rootInput = document.getElementById('ws-root');
                    const repoInput = document.getElementById('ws-repo');
                    const rootPath = rootInput.value.trim();
                    let name = nameInput.value.trim();
                    if (!name && rootPath) { name = folderName(rootPath); }
                    if (!name) {
                        createError.textContent = 'Workspace name is required.';
                        nameInput.focus();
                        return;
                    }
                    if (!rootPath) {
                        createError.textContent = 'Choose a server-side root folder '
                            + '(Browse…).';
                        rootInput.focus();
                        return;
                    }
                    try {
                        let workspace = await EvoCodeApi.post('/api/v1/workspaces', {
                            name: name,
                            rootPath: rootPath
                        });
                        const repoName = repoInput.value.trim();
                        let addedRepo = null;
                        if (repoName && rootPath) {
                            try {
                                workspace = await EvoCodeApi.post('/api/v1/workspaces/'
                                    + workspace.id + '/repositories', {
                                    name: repoName,
                                    localPath: rootPath
                                });
                                const repos = workspace.repositories || [];
                                addedRepo = repos.find((repo) => repo.name === repoName
                                    && repo.localPath === rootPath)
                                    || repos[repos.length - 1] || null;
                            } catch (repoError) {
                                logConsole('warning', 'workspace created but the '
                                    + 'repository could not be added: '
                                    + repoError.message);
                            }
                        }
                        logConsole('success', 'workspace created: ' + workspace.id);
                        saveWorkspaceId(workspace.id);
                        state.workspace = workspace;
                        overlay.remove();
                        refreshWorkspaces(workspace.id, addedRepo ? addedRepo.id : '')
                            .then(() => {
                                renderView('workspace');
                                if (wsPayload.openTab !== false) {
                                    openWorkspace(workspace);
                                } else {
                                    notifyWorkspaceContext();
                                }
                                if (typeof wsPayload.onCreated === 'function') {
                                    try {
                                        wsPayload.onCreated(workspace, addedRepo);
                                    } catch (e) { /* non-fatal */ }
                                }
                            }).catch((e) => reportError('refresh workspaces', e));
                    } catch (e) {
                        createError.textContent = e.message || String(e);
                        reportError('create workspace', e);
                    }
                }
            }]);
            return;
        }
        if (kind === 'new-session') {
            modalTitle(modal, 'New session', overlay);
            const body = modalBody(modal);
            body.appendChild(field('Title', 'sess-title'));
            const makeSelectField = (labelText) => {
                const wrapper = document.createElement('div');
                wrapper.className = 'field';
                const label = document.createElement('label');
                label.textContent = labelText;
                wrapper.appendChild(label);
                return wrapper;
            };
            const wsField = makeSelectField('Workspace');
            body.appendChild(wsField);
            const select = document.createElement('select');
            select.id = 'sess-workspace-select';
            wsField.appendChild(select);
            const repoField = makeSelectField('Repository');
            body.appendChild(repoField);
            const repoSelect = document.createElement('select');
            repoSelect.id = 'sess-repository-select';
            repoField.appendChild(repoSelect);
            const setupHint = document.createElement('div');
            setupHint.className = 'muted';
            setupHint.id = 'sess-setup-hint';
            body.appendChild(setupHint);
            let workspaceList = [];
            const fillRepositories = () => {
                const ws = workspaceList.find((w) => w.id === select.value);
                const repos = (ws && ws.repositories) || [];
                repoSelect.innerHTML = '';
                repoSelect.appendChild(new Option('(no repository selected)', ''));
                repos.forEach((repo) => repoSelect.appendChild(
                    new Option(repo.name || repo.id, repo.id)));
                if (!repos.length) {
                    setupHint.textContent = ws
                        ? 'Workspace "' + ws.name + '" has no repositories. Add one to '
                            + 'connect the project folder this session should work in.'
                        : 'Choose a workspace with a repository. You can add a repository '
                            + 'from the Workspace Explorer, top bar, or Session setup bar.';
                } else {
                    setupHint.textContent = 'Select the workspace and repository this session '
                        + 'should work in. Workspace and repository are persisted in the '
                        + 'session metadata and used as chat project context.';
                }
            };
            EvoCodeApi.get('/api/v1/workspaces').then((workspaces) => {
                workspaceList = workspaces || [];
                state.workspaces = workspaceList;
                select.innerHTML = '';
                workspaceList.forEach((workspace) =>
                    select.appendChild(new Option(workspace.name, workspace.id)));
                if (state.workspace && workspaceList.some((w) => w.id === state.workspace.id)) {
                    select.value = state.workspace.id;
                }
                fillRepositories();
                if (state.repository) { repoSelect.value = state.repository.id; }
            }).catch((e) => {
                setupHint.textContent = 'Workspaces could not be loaded: ' + (e.message || e);
            });
            select.onchange = fillRepositories;
            const addRepoButton = document.createElement('button');
            addRepoButton.className = 'btn btn-small';
            addRepoButton.type = 'button';
            addRepoButton.textContent = '+ Add repository…';
            addRepoButton.title = 'Add a repository project folder to the selected workspace';
            addRepoButton.onclick = () => {
                openModal('add-repository', {
                    workspaceId: select.value,
                    onAdded: (updatedWorkspace, addedRepo) => {
                        const idx = workspaceList.findIndex((w) => w.id === updatedWorkspace.id);
                        if (idx >= 0) { workspaceList[idx] = updatedWorkspace; }
                        else { workspaceList.push(updatedWorkspace); }
                        fillRepositories();
                        if (addedRepo) { repoSelect.value = addedRepo.id; }
                    }
                });
            };
            repoField.appendChild(addRepoButton);
            // per-session runtime/model selection (same shared backend as the RCP IDE)
            const runtimeField = makeSelectField('Runtime');
            body.appendChild(runtimeField);
            const runtimeSelect = document.createElement('select');
            runtimeSelect.id = 'sess-runtime-select';
            runtimeField.appendChild(runtimeSelect);
            EvoCodeRuntimes.populateRuntimeSelect(runtimeSelect, true);
            const modelField = makeSelectField('Model');
            body.appendChild(modelField);
            const modelSelect = document.createElement('select');
            modelSelect.id = 'sess-model-select';
            modelField.appendChild(modelSelect);
            EvoCodeRuntimes.populateModelSelect(modelSelect, null, true);
            runtimeSelect.onchange = () =>
                EvoCodeRuntimes.populateModelSelect(modelSelect, runtimeSelect.value, true);
            const pressureField = makeSelectField('Evolution Pressure (0 = standard path)');
            body.appendChild(pressureField);
            const pressureInput = document.createElement('input');
            pressureInput.id = 'sess-pressure';
            pressureInput.type = 'number';
            pressureInput.min = '0';
            pressureInput.max = '100';
            pressureInput.step = '5';
            pressureInput.value = '0';
            pressureInput.title = 'Higher pressure allows bounded candidate exploration when '
                + 'opportunity is high. Default 0 preserves the standard direct path.';
            pressureField.appendChild(pressureInput);
            modalActions(modal, [{
                label: 'Create', primary: true,
                action: async () => {
                    try {
                        const chosenWs = workspaceList.find((w) => w.id === select.value);
                        const chosenRepo = ((chosenWs && chosenWs.repositories) || [])
                            .find((r) => r.id === repoSelect.value) || null;
                        const created = await EvoCodeApi.post('/api/v1/sessions', {
                            title: document.getElementById('sess-title').value,
                            workspaceId: select.value,
                            providerId: runtimeSelect.value || null,
                            modelId: modelSelect.value || null,
                            evolutionPressure: Number(pressureInput.value) || 0,
                            metadata: chosenRepo ? {
                                repositoryId: chosenRepo.id || '',
                                repositoryName: chosenRepo.name || '',
                                repositoryPath: chosenRepo.localPath || ''
                            } : undefined
                        });
                        logConsole('success', 'session created: ' + created.id);
                        overlay.remove();
                        renderView('sessions');
                        openSession(created);
                    } catch (e) {
                        reportError('create session', e);
                    }
                }
            }]);
            return;
        }
        if (kind === 'submit-task') {
            const session = payload;
            modalTitle(modal, 'Submit task — ' + (session.title || session.id), overlay);
            const body = modalBody(modal);
            body.appendChild(field('Task instructions', 'task-text', 'textarea'));
            // per-task runtime/model override (this run only; selection is preserved)
            const runtimeField = field('Runtime override (optional)', 'task-runtime');
            body.appendChild(runtimeField);
            const runtimeSelect = document.createElement('select');
            runtimeSelect.id = 'task-runtime-select';
            runtimeField.appendChild(runtimeSelect);
            EvoCodeRuntimes.populateRuntimeSelect(runtimeSelect, true);
            const modelField = field('Model override (optional)', 'task-model');
            body.appendChild(modelField);
            const modelSelect = document.createElement('select');
            modelSelect.id = 'task-model-select';
            modelField.appendChild(modelSelect);
            EvoCodeRuntimes.populateModelSelect(modelSelect, null, true);
            runtimeSelect.onchange = () =>
                EvoCodeRuntimes.populateModelSelect(modelSelect, runtimeSelect.value, true);
            const taskPressureField = field('Evolution Pressure override (0 = standard path)',
                'task-pressure');
            body.appendChild(taskPressureField);
            const taskPressureInput = taskPressureField.querySelector('input');
            taskPressureInput.type = 'number';
            taskPressureInput.min = '0';
            taskPressureInput.max = '100';
            taskPressureInput.step = '5';
            taskPressureInput.value = session.evolutionPressure === undefined
                ? '0' : String(session.evolutionPressure);
            taskPressureInput.title = 'Optional per-run Evolution Pressure; 0 preserves the '
                + 'standard direct path.';
            modalActions(modal, [{
                label: 'Submit', primary: true,
                action: async () => {
                    try {
                        await EvoCodeApi.post('/api/v1/sessions/' + session.id + '/start', {
                            task: document.getElementById('task-text').value,
                            providerId: runtimeSelect.value || null,
                            modelId: modelSelect.value || null,
                            evolutionPressure: Number(taskPressureInput.value) || 0
                        });
                        logConsole('task', 'task submitted to ' + session.id);
                        overlay.remove();
                        openSession(session);
                    } catch (e) {
                        reportError('submit task', e);
                    }
                }
            }]);
            return;
        }
        if (kind === 'runtime-edit') {
            EvoCodeRuntimes.buildRuntimeModal(modal, overlay, payload);
            return;
        }
        if (kind === 'runtime-scan') {
            EvoCodeRuntimes.buildScanModal(modal, overlay);
            return;
        }
        if (kind === 'java-tool') {
            const tool = payload;
            modalTitle(modal, tool.name, overlay);
            const body = modalBody(modal);
            body.innerHTML += '<div class="muted" style="margin-bottom:10px">' + tool.desc + '</div>';
            tool.args.forEach((arg) => {
                body.appendChild(field(arg.label, 'arg-' + arg.k, 'text'));
            });
            modalActions(modal, [{
                label: 'Run', primary: true,
                action: async () => {
                    const args = {};
                    tool.args.forEach((arg) => {
                        const value = document.getElementById('arg-' + arg.k).value;
                        if (value) {
                            args[arg.k] = value;
                        }
                    });
                    overlay.remove();
                    await runJavaTool(tool.name, args);
                }
            }]);
            return;
        }
        if (kind === 'rename-confirm') {
            const tool = payload;
            modalTitle(modal, 'Rename — confirmation required', overlay);
            const body = modalBody(modal);
            const warning = document.createElement('div');
            warning.className = 'warning-box';
            warning.textContent = 'java_rename MUTATES source files: the target file is '
                + 'renamed and all references are updated by the JDT refactoring. '
                + 'Repositories marked READ_ONLY reject this operation.';
            body.appendChild(warning);
            tool.args.forEach((arg) => {
                body.appendChild(field(arg.label, 'arg-' + arg.k, 'text'));
            });
            modalActions(modal, [{
                label: 'Rename', primary: true, danger: true,
                action: async () => {
                    const args = {};
                    tool.args.forEach((arg) => {
                        const value = document.getElementById('arg-' + arg.k).value;
                        if (value) {
                            args[arg.k] = value;
                        }
                    });
                    overlay.remove();
                    await runJavaTool(tool.name, args);
                }
            }]);
            return;
        }
        if (kind === 'generic-tool') {
            modalTitle(modal, 'Invoke any tool', overlay);
            const body = modalBody(modal);
            body.appendChild(field('Tool name', 'generic-name', 'text'));
            body.appendChild(field('Arguments (JSON)', 'generic-args', 'textarea'));
            const hint = document.createElement('div');
            hint.className = 'muted';
            hint.textContent = 'Example: {"repository": "javarepo"} — sessionId is added automatically.';
            body.appendChild(hint);
            modalActions(modal, [{
                label: 'Execute', primary: true,
                action: async () => {
                    let args = {};
                    try {
                        args = JSON.parse(document.getElementById('generic-args').value || '{}');
                    } catch (e) {
                        logConsole('error', 'invalid JSON arguments');
                        return;
                    }
                    const name = document.getElementById('generic-name').value;
                    overlay.remove();
                    await runJavaTool(name, args);
                }
            }]);
            return;
        }
        if (kind === 'connection-details') {
            modalTitle(modal, 'Connection details', overlay);
            const body = modalBody(modal);
            body.appendChild(kv('Endpoint', EvoCodeApi.base));
            body.appendChild(kv('State', state.connection));
            body.appendChild(kv('Diagnostic', state.diagnostic || '(none)'));
            if (state.identity) {
                body.appendChild(kv('Backend', state.identity.application
                    + (state.identity.version ? ' ' + state.identity.version : '')));
                body.appendChild(kv('Health', state.identity.status
                    + (state.identity.ready ? ' (ready)' : ' (not ready)')));
                const stages = state.identity.stages;
                const stageText = Object.entries(stages || {})
                    .map(([k, v]) => k + ': ' + v).join(' · ');
                body.appendChild(kv('Stages', stageText || '(none reported)'));
            }
            modalActions(modal, [
                {
                    label: 'Recheck connection', primary: true,
                    action: () => {
                        overlay.remove();
                        recheckConnection();
                    }
                },
                {
                    label: 'Configure endpoint',
                    action: () => {
                        overlay.remove();
                        openModal('auth');
                    }
                }
            ]);
            return;
        }
    }

    function kv(key, value) {
        const row = document.createElement('div');
        row.className = 'kv';
        row.innerHTML = '<span class="k">' + escapeHtml(key) + '</span>'
            + '<span class="v">' + escapeHtml(String(value)) + '</span>';
        return row;
    }

    /**
     * Server-side folder browser. The backend lists real folders on the machine running
     * EVO-Code, so this works in an external browser where the native desktop folder
     * bridge is unavailable.
     */
    function buildFolderBrowser(modal, overlay, payload) {
        modalTitle(modal, 'Select server folder', overlay);
        const body = modalBody(modal);

        const pathRow = document.createElement('div');
        pathRow.className = 'field-row';
        const pathInput = document.createElement('input');
        pathInput.type = 'text';
        pathInput.placeholder = 'Server-side folder path (e.g. ~/projects)';
        pathInput.style.flex = '1 1 auto';
        pathRow.appendChild(pathInput);

        const go = document.createElement('button');
        go.className = 'btn btn-small';
        go.textContent = 'Go';
        pathRow.appendChild(go);

        const up = document.createElement('button');
        up.className = 'btn btn-small';
        up.textContent = 'Up';
        pathRow.appendChild(up);

        const home = document.createElement('button');
        home.className = 'btn btn-small';
        home.textContent = 'Home';
        pathRow.appendChild(home);

        const newFolder = document.createElement('button');
        newFolder.className = 'btn btn-small';
        newFolder.textContent = 'New folder…';
        pathRow.appendChild(newFolder);
        body.appendChild(pathRow);

        const roots = document.createElement('div');
        roots.className = 'folder-roots';
        body.appendChild(roots);

        const list = document.createElement('div');
        list.className = 'folder-list';
        body.appendChild(list);

        const hint = document.createElement('div');
        hint.className = 'muted';
        hint.textContent = 'Only folders are listed. The selected folder must exist on the '
            + 'machine running EVO-Code.';
        body.appendChild(hint);

        let currentPath = '';

        const renderEntry = (name, path, hidden) => {
            const row = document.createElement('div');
            row.className = 'folder-entry' + (hidden ? ' folder-entry-hidden' : '');
            row.innerHTML = '<span class="folder-icon" aria-hidden="true">'
                + '<svg class="evo-icon evo-icon-sm" viewBox="0 0 24 24">'
                + '<path d="M3 7a2 2 0 0 1 2-2h5l2 2h7a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"></path>'
                + '</svg></span>'
                + '<span class="mono">' + escapeHtml(name) + '</span>';
            row.onclick = () => load(path);
            list.appendChild(row);
        };

        const load = async (path) => {
            list.innerHTML = '<div class="muted">Loading…</div>';
            try {
                const query = path ? '?path=' + encodeURIComponent(path) : '';
                const data = await EvoCodeApi.get('/api/v1/filesystem' + query);
                currentPath = data.path || '';
                pathInput.value = currentPath;
                roots.innerHTML = '';
                (data.roots || []).forEach((root) => {
                    const chip = document.createElement('button');
                    chip.className = 'btn btn-small';
                    chip.textContent = root.name;
                    chip.title = root.path;
                    chip.onclick = () => load(root.path);
                    roots.appendChild(chip);
                });
                list.innerHTML = '';
                if (data.parent) {
                    renderEntry('..', data.parent, false);
                }
                (data.entries || []).forEach((entry) => {
                    renderEntry(entry.name + (entry.hidden ? ' (hidden)' : ''),
                        entry.path, entry.hidden);
                });
                if (!(data.entries || []).length) {
                    const empty = document.createElement('div');
                    empty.className = 'muted';
                    empty.textContent = '(no subfolders)';
                    list.appendChild(empty);
                }
                if (data.truncated) {
                    const truncated = document.createElement('div');
                    truncated.className = 'muted';
                    truncated.textContent = 'Showing the first 2000 folders.';
                    list.appendChild(truncated);
                }
            } catch (e) {
                list.innerHTML = '<div class="warning-box">'
                    + escapeHtml(e.message || String(e)) + '</div>';
            }
        };

        go.onclick = () => load(pathInput.value.trim());
        pathInput.onkeydown = (event) => {
            if (event.key === 'Enter') {
                event.preventDefault();
                load(pathInput.value.trim());
            }
        };
        up.onclick = () => {
            // Ask the server for the current path's parent by re-listing it after
            // trimming one segment; the server response also supplies a parent path.
            if (!currentPath) { return; }
            const trimmed = currentPath.replace(/[\\/]+$/, '');
            const index = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
            load(index > 0 ? trimmed.slice(0, index) : currentPath);
        };
        home.onclick = () => load('');
        newFolder.onclick = async () => {
            const name = window.prompt('New folder name');
            if (!name || !name.trim()) { return; }
            try {
                const created = await EvoCodeApi.post('/api/v1/filesystem/directory', {
                    path: (currentPath || '') + '/' + name.trim()
                });
                await load(created.path || currentPath);
            } catch (e) {
                reportError('create folder', e);
            }
        };

        modalActions(modal, [{
            label: 'Cancel',
            action: () => overlay.remove()
        }, {
            label: 'Select this folder', primary: true,
            action: () => {
                if (!currentPath) { return; }
                const selected = currentPath;
                overlay.remove();
                if (typeof payload.onSelect === 'function') {
                    payload.onSelect(selected);
                }
            }
        }]);

        load(payload.initialPath || '');
    }

    /** Repairs a workspace whose root folder was never set. */
    function buildSetWorkspaceRoot(modal, overlay, payload) {
        const workspace = payload.workspace;
        modalTitle(modal, 'Set workspace root', overlay);
        const body = modalBody(modal);

        const info = document.createElement('div');
        info.className = 'muted';
        info.textContent = workspace && workspace.rootPath
            ? 'Current root: ' + workspace.rootPath
            : 'This workspace has no root folder, so its tree cannot be browsed.';
        body.appendChild(info);

        const rootField = document.createElement('div');
        rootField.className = 'field';
        rootField.innerHTML = '<label>Root folder (server path)</label>';
        const rootRow = document.createElement('div');
        rootRow.className = 'field-row';
        const rootInput = document.createElement('input');
        rootInput.type = 'text';
        rootInput.value = (workspace && workspace.rootPath) || '';
        rootInput.placeholder = 'e.g. ~/projects/my-project';
        rootRow.appendChild(rootInput);
        const browse = document.createElement('button');
        browse.className = 'btn btn-small';
        browse.textContent = 'Browse…';
        browse.onclick = () => {
            openModal('folder-browser', {
                initialPath: rootInput.value.trim(),
                onSelect: (selected) => { rootInput.value = selected; }
            });
        };
        rootRow.appendChild(browse);
        rootField.appendChild(rootRow);
        body.appendChild(rootField);

        const error = document.createElement('div');
        error.className = 'muted';
        error.style.color = 'var(--err)';
        body.appendChild(error);

        modalActions(modal, [{
            label: 'Cancel',
            action: () => overlay.remove()
        }, {
            label: 'Save root', primary: true,
            action: async () => {
                const rootPath = rootInput.value.trim();
                if (!rootPath) {
                    error.textContent = 'Choose or enter a server-side folder.';
                    rootInput.focus();
                    return;
                }
                try {
                    const updated = await EvoCodeApi.post('/api/v1/workspaces/'
                        + workspace.id + '/root', { rootPath: rootPath });
                    const index = (state.workspaces || []).findIndex(
                        (candidate) => candidate.id === updated.id);
                    if (index >= 0) { state.workspaces[index] = updated; }
                    overlay.remove();
                    logConsole('success', 'workspace root set: ' + updated.rootPath);
                    openWorkspace(updated);
                } catch (e) {
                    error.textContent = e.message || String(e);
                    reportError('set workspace root', e);
                }
            }
        }]);
    }

    /** Adds a repository folder to a workspace and refreshes workspace/repository setup. */
    function buildAddRepository(modal, overlay, payload) {
        payload = payload || {};
        modalTitle(modal, 'Add repository', overlay);
        const body = modalBody(modal);

        const wsField = document.createElement('div');
        wsField.className = 'field';
        const wsLabel = document.createElement('label');
        wsLabel.textContent = 'Workspace';
        wsField.appendChild(wsLabel);
        const wsSelect = document.createElement('select');
        wsSelect.id = 'add-repo-workspace-select';
        wsField.appendChild(wsSelect);
        body.appendChild(wsField);

        body.appendChild(field('Name', 'add-repo-name'));

        const pathField = document.createElement('div');
        pathField.className = 'field';
        pathField.innerHTML = '<label>Local path (server folder)</label>';
        const pathRow = document.createElement('div');
        pathRow.className = 'field-row';
        const pathInput = document.createElement('input');
        pathInput.type = 'text';
        pathInput.id = 'add-repo-path';
        pathInput.placeholder = '/path/to/project';
        const browse = document.createElement('button');
        browse.className = 'btn btn-small';
        browse.textContent = 'Browse…';
        browse.type = 'button';
        browse.title = 'Choose the project folder on the machine running EVO-Code';
        browse.onclick = () => {
            const nav = window.EvoCodeNav;
            if (nav && nav.hasFolderBridge()) {
                const selected = nav.pickFolder(pathInput.value.trim());
                if (selected) { setRepoPath(selected); }
                return;
            }
            openModal('folder-browser', {
                initialPath: pathInput.value.trim(),
                onSelect: (selected) => setRepoPath(selected)
            });
        };
        const useRoot = document.createElement('button');
        useRoot.className = 'btn btn-small';
        useRoot.type = 'button';
        useRoot.textContent = 'Use workspace root';
        useRoot.title = 'Use the active workspace root folder as the repository path';
        useRoot.onclick = () => {
            const ws = selectedWorkspace();
            if (ws && ws.rootPath) {
                setRepoPath(ws.rootPath);
                const nameInput = document.getElementById('add-repo-name');
                if (nameInput && !nameInput.value.trim()) {
                    nameInput.value = folderName(ws.rootPath);
                }
            }
        };
        pathRow.appendChild(pathInput);
        pathRow.appendChild(browse);
        pathRow.appendChild(useRoot);
        pathField.appendChild(pathRow);
        body.appendChild(pathField);

        function setRepoPath(selected) {
            pathInput.value = selected;
            const nameInput = document.getElementById('add-repo-name');
            if (nameInput && !nameInput.value.trim()) {
                nameInput.value = folderName(selected);
            }
        }

        body.appendChild(field('Remote URL (optional)', 'add-repo-remote'));

        const readOnlyRow = document.createElement('label');
        readOnlyRow.className = 'field';
        readOnlyRow.style.display = 'flex';
        readOnlyRow.style.alignItems = 'center';
        readOnlyRow.style.gap = '6px';
        const readOnly = document.createElement('input');
        readOnly.type = 'checkbox';
        readOnly.id = 'add-repo-readonly';
        const readOnlyText = document.createElement('span');
        readOnlyText.textContent = 'Read-only repository (rejects mutations)';
        readOnlyRow.appendChild(readOnly);
        readOnlyRow.appendChild(readOnlyText);
        body.appendChild(readOnlyRow);

        const hint = document.createElement('div');
        hint.className = 'muted';
        hint.textContent = 'A repository connects a project folder to this workspace. '
            + 'After adding it, choose it in the top bar or the Session setup bar so '
            + 'chats and sessions work in that project.';
        body.appendChild(hint);

        const error = document.createElement('div');
        error.className = 'muted';
        error.style.color = 'var(--err)';
        body.appendChild(error);

        function selectedWorkspace() {
            const wsId = wsSelect.value;
            return (state.workspaces || []).find((w) => w.id === wsId)
                || (state.workspace && state.workspace.id === wsId ? state.workspace : null);
        }

        function populateWorkspaces(list) {
            wsSelect.innerHTML = '';
            if (!list || !list.length) {
                wsSelect.appendChild(new Option('(no workspaces — create one first)', ''));
                return;
            }
            list.forEach((w) => wsSelect.appendChild(new Option(w.name, w.id)));
            const wanted = payload.workspaceId
                || (state.workspace ? state.workspace.id : '') || list[0].id;
            if (list.some((w) => w.id === wanted)) { wsSelect.value = wanted; }
        }

        const applyPrefill = () => {
            if (payload.prefillPath) {
                pathInput.value = payload.prefillPath;
            }
            if (payload.prefillName) {
                const nameInput = document.getElementById('add-repo-name');
                if (nameInput) { nameInput.value = payload.prefillName; }
            }
            if (payload.focusSubmit) {
                const nameInput = document.getElementById('add-repo-name');
                if (nameInput) { nameInput.focus(); nameInput.select(); }
            }
        };

        if (state.workspaces && state.workspaces.length) {
            populateWorkspaces(state.workspaces);
            applyPrefill();
        } else {
            EvoCodeApi.get('/api/v1/workspaces').then((list) => {
                state.workspaces = list || [];
                populateWorkspaces(state.workspaces);
                applyPrefill();
            }).catch((e) => {
                error.textContent = 'Workspaces could not be loaded: ' + (e.message || e);
            });
        }

        wsSelect.onchange = () => {
            if (!pathInput.value.trim()) {
                const ws = selectedWorkspace();
                if (ws && ws.rootPath) {
                    setRepoPath(ws.rootPath);
                }
            }
        };

        modalActions(modal, [{
            label: 'Cancel',
            action: () => overlay.remove()
        }, {
            label: 'Add repository', primary: true,
            action: async () => {
                const wsId = wsSelect.value;
                const name = document.getElementById('add-repo-name').value.trim();
                const localPath = pathInput.value.trim();
                const remoteUrl = document.getElementById('add-repo-remote').value.trim();
                if (!wsId) {
                    error.textContent = 'Choose or create a workspace first.';
                    wsSelect.focus();
                    return;
                }
                if (!name) {
                    error.textContent = 'Repository name is required.';
                    document.getElementById('add-repo-name').focus();
                    return;
                }
                if (!localPath) {
                    error.textContent = 'Local path is required. Use Browse… or Use workspace root.';
                    pathInput.focus();
                    return;
                }
                try {
                    const updated = await EvoCodeApi.post('/api/v1/workspaces/'
                        + encodeURIComponent(wsId) + '/repositories', {
                        name: name,
                        localPath: localPath,
                        remoteUrl: remoteUrl || undefined,
                        branch: '',
                        accessPolicy: readOnly.checked ? 'READ_ONLY' : 'READ_WRITE'
                    });
                    const repos = updated.repositories || [];
                    const added = repos.find((r) => r.name === name
                        && r.localPath === localPath) || repos[repos.length - 1] || null;
                    const index = (state.workspaces || []).findIndex(
                        (candidate) => candidate.id === updated.id);
                    if (index >= 0) { state.workspaces[index] = updated; }
                    else { state.workspaces = (state.workspaces || []).concat([updated]); }
                    state.workspace = updated;
                    saveWorkspaceId(updated.id);
                    overlay.remove();
                    logConsole('success', 'Repository "' + name + '" added to workspace '
                        + (updated.name || updated.id));
                    refreshWorkspaces(updated.id, added ? added.id : '').then(() => {
                        if (added) { selectRepositoryById(added.id); }
                        updateInspector();
                        if (state.view === 'workspace') { renderView('workspace'); }
                        if (typeof payload.onAdded === 'function') {
                            try { payload.onAdded(updated, added); } catch (e) { /* non-fatal */ }
                        }
                    }).catch((e) => reportError('refresh workspaces', e));
                } catch (e) {
                    error.textContent = e.message || String(e);
                    reportError('add repository', e);
                }
            }
        }]);
    }

    /** Renames a workspace and/or changes its server-side root folder. */
    function buildEditWorkspace(modal, overlay, payload) {
        const workspace = payload.workspace;
        if (!workspace) { return; }
        modalTitle(modal, 'Edit workspace', overlay);
        const body = modalBody(modal);

        const nameField = document.createElement('div');
        nameField.className = 'field';
        nameField.innerHTML = '<label>Name</label>';
        const nameInput = document.createElement('input');
        nameInput.type = 'text';
        nameInput.value = workspace.name || '';
        nameField.appendChild(nameInput);
        body.appendChild(nameField);

        const rootField = document.createElement('div');
        rootField.className = 'field';
        rootField.innerHTML = '<label>Root folder (server path)</label>';
        const rootRow = document.createElement('div');
        rootRow.className = 'field-row';
        const rootInput = document.createElement('input');
        rootInput.type = 'text';
        rootInput.value = workspace.rootPath || '';
        rootRow.appendChild(rootInput);
        const browse = document.createElement('button');
        browse.className = 'btn btn-small';
        browse.textContent = 'Browse…';
        browse.onclick = () => {
            const nav = window.EvoCodeNav;
            if (nav && nav.hasFolderBridge()) {
                const selected = nav.pickFolder(rootInput.value);
                if (selected) { rootInput.value = selected; }
                return;
            }
            openModal('folder-browser', {
                initialPath: rootInput.value.trim(),
                onSelect: (selected) => { rootInput.value = selected; }
            });
        };
        rootRow.appendChild(browse);
        rootField.appendChild(rootRow);
        body.appendChild(rootField);

        const hint = document.createElement('div');
        hint.className = 'muted';
        hint.textContent = 'Renaming does not move files. Changing the root changes the '
            + 'folder the explorer and sessions browse; files on disk are not moved.';
        body.appendChild(hint);

        const error = document.createElement('div');
        error.className = 'muted';
        error.style.color = 'var(--err)';
        body.appendChild(error);

        modalActions(modal, [{
            label: 'Cancel',
            action: () => overlay.remove()
        }, {
            label: 'Save', primary: true,
            action: async () => {
                const name = nameInput.value.trim();
                const rootPath = rootInput.value.trim();
                if (!name) {
                    error.textContent = 'Workspace name is required.';
                    nameInput.focus();
                    return;
                }
                if (!rootPath) {
                    error.textContent = 'Choose a server-side root folder.';
                    rootInput.focus();
                    return;
                }
                try {
                    if (name !== workspace.name) {
                        await EvoCodeApi.post('/api/v1/workspaces/' + workspace.id
                            + '/rename', { name: name });
                    }
                    if (rootPath !== workspace.rootPath) {
                        await EvoCodeApi.post('/api/v1/workspaces/' + workspace.id
                            + '/root', { rootPath: rootPath });
                    }
                    const updated = await EvoCodeApi.get('/api/v1/workspaces/'
                        + workspace.id);
                    const index = (state.workspaces || []).findIndex(
                        (candidate) => candidate.id === updated.id);
                    if (index >= 0) { state.workspaces[index] = updated; }
                    overlay.remove();
                    logConsole('success', 'workspace updated: ' + updated.name);
                    refreshTopbarControls();
                    openWorkspace(updated);
                } catch (e) {
                    error.textContent = e.message || String(e);
                    reportError('edit workspace', e);
                }
            }
        }]);
    }

    /** Removes workspace registry entries and their session history (not disk files). */
    function buildRemoveWorkspace(modal, overlay, payload) {
        const workspaces = Array.isArray(payload.workspaces) ? payload.workspaces
            : (payload.workspace ? [payload.workspace] : []);
        if (!workspaces.length) { return; }
        const plural = workspaces.length > 1;
        modalTitle(modal, plural ? 'Remove workspaces' : 'Remove workspace', overlay);
        const body = modalBody(modal);

        const warning = document.createElement('div');
        warning.className = 'warning-box';
        const names = workspaces.map((w) => w.name || w.id);
        const shown = names.length > 6
            ? names.slice(0, 6).join(', ') + ' … (+' + (names.length - 6) + ' more)'
            : names.join(', ');
        warning.textContent = (plural
            ? 'Remove ' + workspaces.length + ' workspaces?\n\n' + shown + '\n\n'
            : 'Remove workspace "' + names[0] + '"?\n\n')
            + 'Their repository registrations and session history will be deleted. '
            + 'Files on disk are NOT deleted.';
        body.appendChild(warning);

        const error = document.createElement('div');
        error.className = 'muted';
        error.style.color = 'var(--err)';
        body.appendChild(error);

        modalActions(modal, [{
            label: 'Cancel',
            action: () => overlay.remove()
        }, {
            label: plural ? 'Remove ' + workspaces.length + ' workspaces'
                : 'Remove workspace',
            primary: true,
            action: async () => {
                const removedIds = new Set();
                const failures = [];
                for (const workspace of workspaces) {
                    try {
                        await EvoCodeApi.del('/api/v1/workspaces/' + workspace.id);
                        removedIds.add(workspace.id);
                        logConsole('success', 'workspace removed: '
                            + (workspace.name || workspace.id));
                    } catch (e) {
                        failures.push((workspace.name || workspace.id) + ': '
                            + (e.message || e));
                    }
                }
                if (removedIds.size) {
                    state.workspaces = (state.workspaces || []).filter(
                        (candidate) => !removedIds.has(candidate.id));
                    if (state.workspace && removedIds.has(state.workspace.id)) {
                        state.workspace = null;
                        saveWorkspaceId('');
                    }
                    if (state.repository) {
                        state.repository = null;
                    }
                    removedIds.forEach((id) => closeTab('workspace:' + id));
                    try {
                        await refreshWorkspaces();
                    } catch (e) {
                        reportError('refresh workspaces after remove', e);
                    }
                    refreshTopbarControls();
                    if (state.view === 'workspace') { renderView('workspace'); }
                }
                if (failures.length) {
                    error.textContent = 'Failed to remove: ' + failures.join('; ');
                    reportError('remove workspace', new Error(failures.join('; ')));
                    return;
                }
                overlay.remove();
            }
        }]);
    }

    /** Removes repository registrations (files on disk are untouched). */
    function buildRemoveRepository(modal, overlay, payload) {
        const repositories = (payload.repositories || []).filter(
            (r) => r && r.workspaceId && r.repositoryId);
        if (!repositories.length) { return; }
        const plural = repositories.length > 1;
        modalTitle(modal, plural ? 'Remove repositories' : 'Remove repository', overlay);
        const body = modalBody(modal);

        const warning = document.createElement('div');
        warning.className = 'warning-box';
        const names = repositories.map((r) => (r.name || r.repositoryId)
            + (r.workspaceName ? ' (' + r.workspaceName + ')' : ''));
        const shown = names.length > 6
            ? names.slice(0, 6).join(', ') + ' … (+' + (names.length - 6) + ' more)'
            : names.join(', ');
        warning.textContent = (plural
            ? 'Remove ' + repositories.length + ' repository registrations?\n\n'
                + shown + '\n\n'
            : 'Remove repository "' + names[0] + '"?\n\n')
            + 'Only repository registrations are removed. Files on disk are NOT deleted.';
        body.appendChild(warning);

        const error = document.createElement('div');
        error.className = 'muted';
        error.style.color = 'var(--err)';
        body.appendChild(error);

        modalActions(modal, [{
            label: 'Cancel',
            action: () => overlay.remove()
        }, {
            label: plural ? 'Remove ' + repositories.length + ' repositories'
                : 'Remove repository',
            primary: true,
            action: async () => {
                const failures = [];
                let changed = false;
                const affectedWorkspaces = new Set();
                for (const repo of repositories) {
                    try {
                        const updated = await EvoCodeApi.del('/api/v1/workspaces/'
                            + encodeURIComponent(repo.workspaceId) + '/repositories/'
                            + encodeURIComponent(repo.repositoryId));
                        if (updated && updated.id) {
                            const index = (state.workspaces || []).findIndex(
                                (candidate) => candidate.id === updated.id);
                            if (index >= 0) { state.workspaces[index] = updated; }
                            if (state.workspace && state.workspace.id === updated.id) {
                                state.workspace = updated;
                            }
                            affectedWorkspaces.add(updated.id);
                        }
                        changed = true;
                        logConsole('success', 'repository removed: '
                            + (repo.name || repo.repositoryId));
                    } catch (e) {
                        failures.push((repo.name || repo.repositoryId) + ': '
                            + (e.message || e));
                    }
                }
                if (state.repository && repositories.some(
                    (r) => r.repositoryId === state.repository.id)) {
                    state.repository = null;
                }
                if (changed) {
                    try {
                        await refreshWorkspaces(state.workspace
                            ? state.workspace.id : undefined);
                    } catch (e) {
                        reportError('refresh workspaces after repository remove', e);
                    }
                    if (state.view === 'workspace') { renderView('workspace'); }
                    if (state.workspace && affectedWorkspaces.has(state.workspace.id)) {
                        openWorkspace(state.workspace);
                    }
                }
                if (failures.length) {
                    error.textContent = 'Failed to remove: ' + failures.join('; ');
                    reportError('remove repository', new Error(failures.join('; ')));
                    return;
                }
                overlay.remove();
            }
        }]);
    }

    function modalTitle(modal, text, overlay) {
        const title = document.createElement('div');
        title.className = 'modal-title';
        title.innerHTML = '<span>' + escapeHtml(text) + '</span>'
            + '<span class="close" onclick="this.closest(\'.overlay\').remove()">✕</span>';
        modal.appendChild(title);
    }

    function modalBody(modal) {
        const body = document.createElement('div');
        body.className = 'modal-body';
        modal.appendChild(body);
        return body;
    }

    function modalActions(modal, actions) {
        const bar = document.createElement('div');
        bar.className = 'modal-actions';
        for (const action of actions) {
            const btn = document.createElement('button');
            btn.className = 'btn' + (action.primary ? ' btn-primary' : '')
                + (action.danger ? ' btn-danger' : '');
            btn.textContent = action.label;
            btn.onclick = action.action;
            bar.appendChild(btn);
        }
        modal.appendChild(bar);
    }

    function field(label, id, type) {
        const wrapper = document.createElement('div');
        wrapper.className = 'field';
        wrapper.innerHTML = '<label>' + escapeHtml(label) + '</label>';
        if (type === 'textarea') {
            wrapper.innerHTML += '<textarea id="' + id + '" rows="6"></textarea>';
        } else {
            wrapper.innerHTML += '<input type="text" id="' + id + '">';
        }
        return wrapper;
    }

    function escapeHtml(text) {
        return EvoCodeExplorer.escapeHtml(text);
    }

    return {
        init,
        openTab,
        openChat,
        newChat: openChat,
        setTabTitle,
        openWorkspace,
        selectWorkspaceById,
        selectRepositoryById,
        openAddRepositoryModal,
        browseAndAddRepository,
        refreshWorkspaces,
        getWorkspaceContext,
        onWorkspaceContext,
        openSession,
        openModal,
        createMultiSelection,
        showContextMenu,
        logConsole,
        reportError,
        onToolResult,
        setConnectionStatus,
        recheckConnection,
        providerProblem: showProviderProblem,
        getSelection: getSelection,
        setSelection: setSelection,
        onSelection: onSelection,
        cycleDensity: cycleDensity,
        getDensity: () => document.documentElement.getAttribute('data-density') || 'standard',
        updateInspector: updateInspector,
        modelHealth: modelHealth,
        recordModelFailure: recordModelFailure,
        clearModelHealth: clearModelHealth,
        hasRuntime: hasRuntime,
        switchRuntime: switchRuntime,
        alternativeRuntime: alternativeRuntime,
        openWorkspaceRootEditor: (workspace) =>
            openModal('set-workspace-root', { workspace: workspace }),
        renderRuntimesNow: () => {
            if (state.view === 'runtimes') {
                EvoCodeRuntimes.renderRuntimes(document.getElementById('left-content'));
            }
            refreshTopbarControls();
        },
        get connectionState() { return state.connection; },
        get activeSession() { return state.activeSession; },
        get activeSessionObj() { return state.activeSession; }
    };
})();

document.addEventListener('DOMContentLoaded', () => {
    EvoCodeApp.init();
    const cleanButton = document.getElementById('btn-clean');
    if (cleanButton) {
        cleanButton.onclick = (event) => {
            event.preventDefault();
            window.EvoCodeClean.open('GLOBAL', () => Ui_refreshAll());
        };
    }
});

function Ui_refreshAll() {
    if (window.EvoCodeApp && typeof EvoCodeApp.refreshWorkspaces === 'function') {
        EvoCodeApp.refreshWorkspaces();
    }
    if (window.location && window.location.hash) {
        window.dispatchEvent(new Event('hashchange'));
    }
}
