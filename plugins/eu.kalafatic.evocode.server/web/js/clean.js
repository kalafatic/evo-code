/**
 * EVO-Code unified CLEAN UI (shared by the main web UI and settings page).
 * Always previews through /api/v1/clean/preview, shows the complete category table
 * and exact object details (IDs, locations, sizes, blocked/excluded reasons), requires
 * explicit confirmation, then calls /api/v1/clean/execute through the same backend
 * cleanup service used by the RCP desktop UI.
 */
window.EvoCodeClean = (function () {
    "use strict";

    function esc(value) {
        return String(value == null ? "" : value)
            .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;");
    }

    function closeOverlay() {
        const existing = document.getElementById("evo-code-clean-overlay");
        if (existing) {
            existing.remove();
        }
    }

    function shell(title) {
        closeOverlay();
        const overlay = document.createElement("div");
        overlay.id = "evo-code-clean-overlay";
        overlay.style.cssText = "position:fixed;inset:0;z-index:99999;background:rgba(0,0,0,.55);"
            + "display:flex;align-items:center;justify-content:center;padding:18px;";
        const modal = document.createElement("div");
        modal.style.cssText = "background:var(--surface,#fff);color:var(--text,#111);"
            + "border:1px solid var(--border,#888);border-radius:8px;padding:16px;"
            + "max-width:1100px;width:100%;max-height:90vh;overflow:auto;"
            + "box-shadow:0 10px 30px rgba(0,0,0,.35);";
        const heading = document.createElement("h3");
        heading.style.margin = "0 0 10px";
        heading.textContent = title;
        modal.appendChild(heading);
        overlay.appendChild(modal);
        document.body.appendChild(overlay);
        return modal;
    }

    function errorMessage(e) {
        return e && e.message ? e.message : String(e);
    }

    async function open(scope, onDone) {
        const effectiveScope = scope && String(scope).trim() ? String(scope).trim() : "GLOBAL";
        let preview;
        try {
            preview = await EvoCodeApi.post("/api/v1/clean/preview", { scope: effectiveScope });
        } catch (e) {
            const modal = shell("CLEAN preview failed");
            const p = document.createElement("p");
            p.textContent = "CLEAN preview failed: " + errorMessage(e);
            modal.appendChild(p);
            appendCloseButton(modal);
            return;
        }
        renderPreview(preview, effectiveScope, onDone);
    }

    function appendCloseButton(modal, onDone) {
        const actions = document.createElement("div");
        actions.style.cssText = "display:flex;justify-content:flex-end;gap:8px;margin-top:12px;";
        const close = document.createElement("button");
        close.className = "btn";
        close.textContent = "Close";
        close.onclick = () => {
            closeOverlay();
            if (typeof onDone === "function") {
                try { onDone(); } catch (e) { /* ignore */ }
            }
        };
        actions.appendChild(close);
        modal.appendChild(actions);
    }

    function renderPreview(preview, scope, onDone) {
        const modal = shell("CLEAN preview — " + (preview.scope || scope));
        const intro = document.createElement("p");
        intro.textContent = "Nothing has been deleted yet. Review the exact objects and "
            + "reasons below, then confirm to execute CLEAN.";
        modal.appendChild(intro);

        const table = document.createElement("table");
        table.className = "table";
        table.style.width = "100%";
        table.innerHTML = "<thead><tr><th>Category</th><th>Found</th><th>Retained</th>"
            + "<th>To delete</th><th>Blocked</th><th>Excluded</th></tr></thead>";
        const tbody = document.createElement("tbody");
        const details = [];
        for (const category of (preview.categories || [])) {
            const tr = document.createElement("tr");
            tr.innerHTML = "<td>" + esc(category.category) + "</td>"
                + "<td>" + esc(category.found) + "</td>"
                + "<td>" + esc(category.retained) + "</td>"
                + "<td>" + esc(category.toDelete) + "</td>"
                + "<td>" + esc(category.blocked) + "</td>"
                + "<td>" + esc(category.excluded) + "</td>";
            tbody.appendChild(tr);
            for (const item of (category.items || [])) {
                let line = "[" + item.action + "] " + item.category + "/" + (item.subCategory || "")
                    + "  id=" + item.objectId + "  location=" + (item.location || "");
                if (item.sizeBytes) {
                    line += "  size=" + item.sizeBytes + " bytes";
                }
                if (item.reason) {
                    line += "  reason=" + item.reason;
                }
                details.push(line);
            }
        }
        table.appendChild(tbody);
        modal.appendChild(table);

        const detailLabel = document.createElement("div");
        detailLabel.style.cssText = "margin:10px 0 4px;font-weight:600;";
        detailLabel.textContent = "Exact objects and reasons:";
        modal.appendChild(detailLabel);
        const pre = document.createElement("pre");
        pre.style.cssText = "max-height:36vh;overflow:auto;white-space:pre-wrap;"
            + "border:1px solid var(--border,#ccc);padding:8px;margin:0;font-size:12px;";
        pre.textContent = details.join("\n");
        modal.appendChild(pre);

        let blockedTotal = 0;
        for (const category of (preview.categories || [])) {
            blockedTotal += Number(category.blocked || 0);
        }
        if (blockedTotal > 0) {
            const warn = document.createElement("p");
            warn.style.cssText = "color:#9a1c1c;font-weight:600;";
            warn.textContent = blockedTotal + " blocked metadata reference(s) will also be "
                + "removed by CLEAN (active/stale sessions, chats, project/repository "
                + "registrations and app-owned caches). User source working trees and Git "
                + "repositories are never deleted.";
            modal.appendChild(warn);
        }

        const actions = document.createElement("div");
        actions.style.cssText = "display:flex;justify-content:flex-end;gap:8px;margin-top:12px;";
        const cancel = document.createElement("button");
        cancel.className = "btn";
        cancel.textContent = "Cancel";
        cancel.onclick = () => closeOverlay();
        const confirm = document.createElement("button");
        confirm.className = "btn btn-primary";
        confirm.textContent = "CLEAN — Confirm and execute";
        confirm.onclick = () => execute(preview.operationId, preview.scope || scope,
            blockedTotal > 0, onDone);
        actions.appendChild(cancel);
        actions.appendChild(confirm);
        modal.appendChild(actions);
    }

    async function execute(operationId, scope, force, onDone) {
        const modal = shell(force ? "Executing FORCE DELETE CLEAN…" : "Executing CLEAN…");
        const p = document.createElement("p");
        p.textContent = (force ? "Executing FORCE DELETE CLEAN operation " : "Executing CLEAN operation ")
            + operationId + "…";
        modal.appendChild(p);
        try {
            const result = await EvoCodeApi.post("/api/v1/clean/execute", {
                operationId: operationId,
                scope: scope,
                confirm: true,
                force: !!force
            });
            renderResult(result, onDone);
            if (typeof window !== "undefined") {
                window.dispatchEvent(new CustomEvent("evo-code:clean-completed",
                    { detail: result }));
            }
        } catch (e) {
            const failed = shell("CLEAN execution failed");
            const msg = document.createElement("p");
            msg.textContent = "CLEAN execution failed: " + errorMessage(e);
            failed.appendChild(msg);
            appendCloseButton(failed, onDone);
        }
    }

    function renderResult(result, onDone) {
        const modal = shell("CLEAN complete — " + (result.status || ""));
        const summary = document.createElement("p");
        summary.textContent = "Status: " + (result.status || "") + " · Operation: "
            + (result.operationId || "") + " · Manifest: " + (result.manifestPath || "");
        modal.appendChild(summary);

        const failures = (result.items || []).filter((i) => i.result === "FAILED");
        if (failures.length) {
            const label = document.createElement("div");
            label.style.cssText = "font-weight:600;margin:8px 0 4px;";
            label.textContent = "Failed deletions (" + failures.length + "):";
            modal.appendChild(label);
            const list = document.createElement("pre");
            list.style.cssText = "max-height:30vh;overflow:auto;white-space:pre-wrap;"
                + "border:1px solid #c0392b;padding:8px;font-size:12px;";
            list.textContent = failures.map((f) => "[" + f.category + "] " + f.objectId
                + " — " + (f.failureReason || "")).join("\n");
            modal.appendChild(list);
        } else {
            const ok = document.createElement("p");
            ok.textContent = "All planned deletions completed; no failures recorded.";
            modal.appendChild(ok);
        }
        appendCloseButton(modal, onDone);
    }

    return { open };
})();
