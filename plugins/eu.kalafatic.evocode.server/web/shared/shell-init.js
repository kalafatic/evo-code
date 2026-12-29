/*
 * EVO-Code shell integration — wires the shared EVOShell foundation onto the
 * Darwin Code application shell. Layout-only: it never re-implements backend or
 * application logic, only the resizable/collapsible workbench panels, bottom
 * dock states, command palette, keyboard shortcuts and layout persistence.
 *
 * Persisted keys (localStorage):
 *   evo.shell.evo-code.left.width / evo-code.right.width / evo-code.bottom.height
 *   evo.shell.evo-code.left / evo-code.right / evo-code.bottom      (shown|hidden)
 *   evo-code.bottom.state    (normal|minimized|maximized)
 *   evo-code.bottom.tab / evo-code.inspector.tab (owned by app.js)
 */
(function () {
    "use strict";

    var STORE = "evo.shell.";
    var DEFAULTS = {
        left: { size: 260, min: 220, max: 420 },
        right: { size: 300, min: 240, max: 460 },
        bottom: { size: 180, min: 90, max: 600 }
    };

    function onReady(fn) {
        if (document.readyState === "loading") {
            document.addEventListener("DOMContentLoaded", fn);
        } else {
            fn();
        }
    }

    function read(key, fallback) {
        try {
            var value = localStorage.getItem(key);
            return value != null ? value : fallback;
        } catch (e) {
            return fallback;
        }
    }

    function write(key, value) {
        try { localStorage.setItem(key, value); } catch (e) { /* storage unavailable */ }
    }

    function remove(key) {
        try { localStorage.removeItem(key); } catch (e) { /* storage unavailable */ }
    }

    onReady(function () {
        if (!window.EVOShell) {
            return;
        }
        var left = document.getElementById("left-panel");
        var work = document.getElementById("work-area");
        var right = document.getElementById("right-panel");
        var main = document.getElementById("main");
        var bottom = document.getElementById("bottom-panel");

        if (!left || !work || !right || !main || !bottom) {
            return; // shell missing — do not touch anything.
        }

        // Wire the shared shell foundation (Ctrl+K palette + shortcut dispatch).
        EVOShell.init({});

        var splitters = {};
        var normalBottomHeight = DEFAULTS.bottom.size;
        var bottomState = "normal";

        function persistedVisibility(key) {
            return read(STORE + key, "shown") !== "hidden";
        }

        function setVisibility(panel, key, handle, button, visible, persist) {
            if (!panel) { return; }
            panel.hidden = !visible;
            if (handle) { handle.hidden = !visible; }
            if (button) {
                button.classList.toggle("active", visible);
                button.setAttribute("aria-pressed", visible ? "true" : "false");
            }
            if (persist) {
                write(STORE + key, visible ? "shown" : "hidden");
            }
        }

        // ---- bottom dock states: normal | minimized | maximized ----
        function maximizedHeight() {
            var viewport = window.innerHeight || 900;
            return Math.max(300, Math.min(DEFAULTS.bottom.max,
                Math.round(viewport * 0.55)));
        }

        function applyBottomState(state, persist) {
            var next = state === "minimized" || state === "maximized"
                ? state : "normal";
            bottom.classList.remove("bottom-minimized", "bottom-maximized");
            if (next === "minimized") {
                bottom.classList.add("bottom-minimized");
                bottom.style.height = "";
            } else if (next === "maximized") {
                bottom.classList.add("bottom-maximized");
                bottom.style.height = maximizedHeight() + "px";
            } else {
                bottom.style.height = normalBottomHeight + "px";
            }
            bottomState = next;
            var minBtn = document.getElementById("btn-bottom-minimize");
            var maxBtn = document.getElementById("btn-bottom-maximize");
            if (minBtn) {
                minBtn.classList.toggle("active", next === "minimized");
                minBtn.title = next === "minimized"
                    ? "Restore panel (Ctrl+J)" : "Minimize panel";
                minBtn.setAttribute("aria-pressed", next === "minimized" ? "true" : "false");
            }
            if (maxBtn) {
                maxBtn.classList.toggle("active", next === "maximized");
                maxBtn.title = next === "maximized"
                    ? "Restore panel size" : "Maximize panel";
                maxBtn.setAttribute("aria-pressed", next === "maximized" ? "true" : "false");
            }
            if (persist) {
                write("evo-code.bottom.state", next);
            }
        }

        // Draggable splitters (persisted, double-click to reset to default).
        if (left.nextElementSibling === work || work.previousElementSibling === left) {
            splitters.left = EVOShell.split(left, work, {
                direction: "horizontal", side: "before",
                storageKey: "evo-code.left.width",
                defaultSize: DEFAULTS.left.size,
                min: DEFAULTS.left.min, max: DEFAULTS.left.max
            });
        }
        if (work.nextElementSibling === right || right.previousElementSibling === work) {
            splitters.right = EVOShell.split(work, right, {
                direction: "horizontal", side: "after",
                storageKey: "evo-code.right.width",
                defaultSize: DEFAULTS.right.size,
                min: DEFAULTS.right.min, max: DEFAULTS.right.max
            });
        }
        if (main.nextElementSibling === bottom) {
            splitters.bottom = EVOShell.split(main, bottom, {
                direction: "vertical", side: "after",
                storageKey: "evo-code.bottom.height",
                defaultSize: DEFAULTS.bottom.size,
                min: DEFAULTS.bottom.min, max: DEFAULTS.bottom.max,
                onResizeStart: function () {
                    // Leaving a minimized/maximized state: restore the normal
                    // baseline height before the drag computes its start size.
                    if (bottomState !== "normal") {
                        applyBottomState("normal", true);
                    }
                },
                onResizeEnd: function (size) {
                    if (bottomState === "normal" && size >= DEFAULTS.bottom.min) {
                        normalBottomHeight = size;
                    }
                }
            });
        }
        var savedBottomSize = parseInt(read(STORE + "evo-code.bottom.height", ""), 10);
        if (isFinite(savedBottomSize) && savedBottomSize >= DEFAULTS.bottom.min) {
            normalBottomHeight = savedBottomSize;
        }
        applyBottomState(read("evo-code.bottom.state", "normal"), false);

        // ---- visibility (persisted; restore on load) ----
        var btnToggleLeft = document.getElementById("btn-toggle-left");
        var btnToggleRight = document.getElementById("btn-toggle-right");
        var btnToggleBottom = document.getElementById("btn-toggle-bottom");
        var btnLeftCollapse = document.getElementById("btn-left-collapse");
        var btnRightCollapse = document.getElementById("btn-right-collapse");
        var btnBottomClose = document.getElementById("btn-bottom-close");
        var btnBottomMin = document.getElementById("btn-bottom-minimize");
        var btnBottomMax = document.getElementById("btn-bottom-maximize");
        var btnRestore = document.getElementById("btn-restore-layout");

        var leftHandle = splitters.left ? splitters.left.handle : null;
        var rightHandle = splitters.right ? splitters.right.handle : null;
        var bottomHandle = splitters.bottom ? splitters.bottom.handle : null;

        function showLeft(visible, persist) {
            setVisibility(left, "evo-code.left", leftHandle, btnToggleLeft, visible, persist);
        }
        function showRight(visible, persist) {
            setVisibility(right, "evo-code.right", rightHandle, btnToggleRight, visible, persist);
        }
        function showBottom(visible, persist) {
            setVisibility(bottom, "evo-code.bottom", bottomHandle, btnToggleBottom, visible, persist);
        }
        function toggleLeft() {
            showLeft(left.hidden, true);
        }
        function toggleRight() {
            showRight(right.hidden, true);
        }
        function toggleBottom() {
            if (bottom.hidden) {
                showBottom(true, true);
                if (bottomState === "minimized") {
                    applyBottomState("normal", true);
                }
            } else if (bottomState === "minimized") {
                applyBottomState("normal", true);
            } else {
                showBottom(false, true);
            }
        }

        showLeft(persistedVisibility("evo-code.left"), false);
        showRight(persistedVisibility("evo-code.right"), false);
        showBottom(persistedVisibility("evo-code.bottom"), false);

        if (btnToggleLeft) { btnToggleLeft.onclick = toggleLeft; }
        if (btnLeftCollapse) { btnLeftCollapse.onclick = function () { showLeft(false, true); }; }
        if (btnToggleRight) { btnToggleRight.onclick = toggleRight; }
        if (btnRightCollapse) { btnRightCollapse.onclick = function () { showRight(false, true); }; }
        if (btnToggleBottom) { btnToggleBottom.onclick = toggleBottom; }
        if (btnBottomClose) { btnBottomClose.onclick = function () { showBottom(false, true); }; }
        if (btnBottomMin) {
            btnBottomMin.onclick = function () {
                if (bottom.hidden) { showBottom(true, true); }
                applyBottomState(bottomState === "minimized" ? "normal" : "minimized", true);
            };
        }
        if (btnBottomMax) {
            btnBottomMax.onclick = function () {
                if (bottom.hidden) { showBottom(true, true); }
                applyBottomState(bottomState === "maximized" ? "normal" : "maximized", true);
            };
        }

        function restoreLayout() {
            remove(STORE + "evo-code.left.width");
            remove(STORE + "evo-code.right.width");
            remove(STORE + "evo-code.bottom.height");
            remove(STORE + "evo-code.left");
            remove(STORE + "evo-code.right");
            remove(STORE + "evo-code.bottom");
            remove("evo-code.bottom.state");
            normalBottomHeight = DEFAULTS.bottom.size;
            if (splitters.left && splitters.left.apply) { splitters.left.apply(DEFAULTS.left.size); }
            if (splitters.right && splitters.right.apply) { splitters.right.apply(DEFAULTS.right.size); }
            if (splitters.bottom && splitters.bottom.apply) { splitters.bottom.apply(DEFAULTS.bottom.size); }
            showLeft(true, false);
            showRight(true, false);
            showBottom(true, false);
            applyBottomState("normal", false);
            var consoleTab = document.querySelector('.bottom-tab[data-panel="console"]');
            if (consoleTab) { consoleTab.click(); }
            var contextTab = document.querySelector('.inspector-tab[data-rtab="context"]');
            if (contextTab) { contextTab.click(); }
            if (window.EvoCodeApp && EvoCodeApp.logConsole) {
                EvoCodeApp.logConsole("info", "Layout restored to defaults.");
            }
        }
        if (btnRestore) { btnRestore.onclick = restoreLayout; }

        // Notifications / events requests (app.js dispatches).
        document.addEventListener("evo-code:show-bottom", function () {
            showBottom(true, true);
            if (bottomState === "minimized") {
                applyBottomState("normal", true);
            }
        });

        window.addEventListener("resize", function () {
            if (bottomState === "maximized") {
                bottom.style.height = maximizedHeight() + "px";
            }
        });

        // ---- command palette entries (safe DOM-level actions only) ----
        EVOShell.commands({ label: "Toggle theme", keywords: ["dark", "light", "theme"],
            action: function () {
                var btn = document.getElementById("btn-theme");
                if (btn) {
                    btn.click();
                } else {
                    var next = EVOShell.themeToggle("evo-code.theme");
                    write("evo-code.theme", next);
                }
            } });
        EVOShell.commands({ label: "Cycle UI density", keywords: ["density", "compact", "comfortable"],
            action: function () {
                if (window.EvoCodeApp && EvoCodeApp.cycleDensity) {
                    EvoCodeApp.cycleDensity();
                } else {
                    var btn = document.getElementById("btn-density");
                    if (btn) { btn.click(); }
                }
            } });
        EVOShell.commands({ label: "Toggle left sidebar", keywords: ["sidebar", "navigation", "navigator"],
            shortcut: "Ctrl+B", action: toggleLeft });
        EVOShell.commands({ label: "Toggle context inspector", keywords: ["context", "inspector"],
            shortcut: "Ctrl+Shift+B", action: toggleRight });
        EVOShell.commands({ label: "Toggle bottom panel", keywords: ["console", "terminal", "logs"],
            shortcut: "Ctrl+J", action: toggleBottom });
        EVOShell.commands({ label: "Minimize bottom panel", keywords: ["dock", "minimize", "console"],
            action: function () { applyBottomState("minimized", true); } });
        EVOShell.commands({ label: "Maximize bottom panel", keywords: ["dock", "maximize", "console"],
            action: function () { applyBottomState("maximized", true); } });
        EVOShell.commands({ label: "Restore default layout", keywords: ["layout", "reset", "panels"],
            action: restoreLayout });
        EVOShell.commands({ label: "Open notifications & events", keywords: ["notifications", "events"],
            action: function () {
                var btn = document.getElementById("btn-notifications");
                if (btn) { btn.click(); }
            } });
        EVOShell.commands({ label: "Focus navigator filter", keywords: ["search", "filter", "nav"],
            action: function () {
                var input = document.getElementById("left-search");
                if (input) { showLeft(true, true); input.focus(); input.select(); }
            } });
        EVOShell.commands({ label: "Clear console", keywords: ["clear"],
            action: function () {
                var c = document.getElementById("panel-console");
                if (c) { c.textContent = ""; }
            } });

        // Global shortcuts (non-typing only; Ctrl+K is handled by the shell).
        EVOShell.onShortcut("Ctrl+b", toggleLeft);
        EVOShell.onShortcut("Ctrl+j", toggleBottom);
        EVOShell.onShortcut("Ctrl+Shift+b", toggleRight);
        EVOShell.onShortcut("Ctrl+Shift+d", function () {
            var btn = document.getElementById("btn-density");
            if (btn) { btn.click(); }
        });
    });
})();
