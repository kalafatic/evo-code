/**
 * Engineering Task Orchestration (ETO) workbench: workflow overview, requirements,
 * clarification questions/approvals, task graph, verification, resources and acceptance.
 */
window.EvoCodeEto = (function () {
    "use strict";
    let pollTimer = null;
    let currentWorkflow = null;

    function el(tag, cls, text) {
        const n = document.createElement(tag);
        if (cls) n.className = cls;
        if (text !== undefined) n.textContent = text;
        return n;
    }

    function esc(v) {
        return String(v == null ? "" : v).replace(/&/g, "&amp;").replace(/</g, "&lt;")
            .replace(/>/g, "&gt;").replace(/"/g, "&quot;");
    }

    function badge(state) {
        const cls = String(state || "").toUpperCase();
        const ok = ["COMPLETED", "PASSED", "READY_FOR_IMPLEMENTATION", "ACCEPTED"].includes(cls);
        const bad = ["FAILED", "BLOCKED", "CANCELLED", "DENIED", "PARTIALLY_COMPLETED"].includes(cls);
        return '<span class="badge ' + (ok ? "badge-completed" : bad ? "badge-failed" : "badge") + '">'
            + esc(state) + '</span>';
    }

    async function render(container) {
        if (pollTimer) { clearTimeout(pollTimer); pollTimer = null; }
        container.innerHTML = '';
        const wrap = el('div', 'eto-view');
        container.appendChild(wrap);
        const title = el('div', 'section-title', 'Engineering Task Orchestration (ETO)');
        wrap.appendChild(title);
        wrap.appendChild(el('div', 'muted',
            'Persistent engineering lifecycle: requirements → clarification → discovery → resources → '
            + 'planning → implementation → verification → recovery → acceptance → delivery.'));

        const createBox = el('div', 'card eto-create');
        const formTitle = el('input');
        formTitle.placeholder = 'Workflow title (optional)';
        const assignment = el('textarea');
        assignment.rows = 4;
        assignment.placeholder = 'Engineering assignment. Use "Acceptance criteria:" lines for explicit '
            + 'verification. Blocking ambiguity (e.g., "either A or B", TBD, conflicting constraints) '
            + 'will pause for clarification. Resource hints: gpu_vram_mb:4096, ram_mb:512, cpu:4.';
        const wsSelect = el('select');
        wsSelect.appendChild(new Option('(active workspace)', ''));
        try {
            const workspaces = await EvoCodeApi.get('/api/v1/workspaces');
            (workspaces || []).forEach((w) => wsSelect.appendChild(new Option(w.name, w.id)));
            const ctx = EvoCodeApp.getWorkspaceContext ? EvoCodeApp.getWorkspaceContext() : null;
            if (ctx && ctx.workspaceId) wsSelect.value = ctx.workspaceId;
        } catch (e) { /* workspace list optional */ }
        const autoRun = el('input');
        autoRun.type = 'checkbox'; autoRun.checked = true;
        const autoLabel = el('label', 'eto-inline');
        autoLabel.appendChild(autoRun); autoLabel.appendChild(document.createTextNode(' Start automatically'));
        const createBtn = el('button', 'btn btn-primary', 'Create ETO workflow');
        createBox.appendChild(el('div', 'eto-label', 'Title'));
        createBox.appendChild(formTitle);
        createBox.appendChild(el('div', 'eto-label', 'Assignment'));
        createBox.appendChild(assignment);
        const row = el('div', 'eto-inline');
        row.appendChild(el('span', 'eto-label', 'Workspace '));
        row.appendChild(wsSelect);
        row.appendChild(autoLabel);
        row.appendChild(createBtn);
        createBox.appendChild(row);
        createBtn.onclick = async () => {
            if (!assignment.value.trim()) { EvoCodeApp.logConsole('error', 'Enter an ETO assignment.'); return; }
            createBtn.disabled = true;
            try {
                const wf = await EvoCodeApi.post('/api/v1/eto/workflows', {
                    title: formTitle.value.trim() || undefined,
                    assignment: assignment.value.trim(),
                    workspaceId: wsSelect.value || undefined,
                    autoRun: autoRun.checked
                });
                EvoCodeApp.logConsole('success', 'ETO workflow created: ' + wf.id);
                assignment.value = '';
                await render(container);
                await showDetail(wrap, wf.id);
            } catch (e) {
                EvoCodeApp.logConsole('error', 'Create ETO workflow failed: ' + (e.message || e));
            } finally { createBtn.disabled = false; }
        };
        wrap.appendChild(createBox);

        const listBox = el('div', 'eto-list');
        wrap.appendChild(listBox);
        const detailBox = el('div', 'eto-detail');
        wrap.appendChild(detailBox);
        try {
            const list = await EvoCodeApi.get('/api/v1/eto/workflows');
            if (!list || !list.length) {
                listBox.appendChild(el('div', 'empty-note', 'No ETO workflows yet.'));
            } else {
                const table = el('table');
                table.className = 'table';
                table.innerHTML = '<thead><tr><th>Workflow</th><th>State</th><th>Stage</th>'
                    + '<th>Progress</th><th>Completion</th><th>Updated</th></tr></thead><tbody></tbody>';
                const tbody = table.querySelector('tbody');
                list.forEach((wf) => {
                    const tr = el('tr');
                    tr.className = 'eto-row';
                    tr.innerHTML = '<td><strong>' + esc(wf.title) + '</strong><div class="muted mono">'
                        + esc(wf.id) + '</div></td><td>' + badge(wf.state) + '</td><td>' + esc(wf.stage)
                        + '</td><td>' + esc(wf.tasksCompleted || 0) + '/' + esc(wf.tasks || 0)
                        + ' tasks'
                        + (wf.openQuestions ? ' · <span class="eto-warn">' + esc(wf.openQuestions)
                            + ' open question(s)</span>' : '') + '</td><td>'
                        + esc(wf.completionStatus || '—') + '</td><td>' + esc(wf.updatedAt) + '</td>';
                    tr.onclick = () => showDetail(detailBox, wf.id);
                    tbody.appendChild(tr);
                });
                listBox.appendChild(table);
            }
        } catch (e) {
            listBox.appendChild(el('div', 'warning-box', 'ETO workflows could not be loaded: '
                + (e.message || e)));
        }
        if (currentWorkflow) { await showDetail(detailBox, currentWorkflow); }
    }

    async function showDetail(container, workflowId) {
        currentWorkflow = workflowId;
        if (pollTimer) { clearTimeout(pollTimer); pollTimer = null; }
        container.innerHTML = '';
        let wf;
        try { wf = await EvoCodeApi.get('/api/v1/eto/workflows/' + encodeURIComponent(workflowId)); }
        catch (e) {
            container.appendChild(el('div', 'warning-box', 'ETO workflow detail failed: '
                + (e.message || e)));
            return;
        }
        const card = el('div', 'card eto-detail-card');
        const head = el('div', 'eto-detail-head');
        head.innerHTML = '<div><strong>' + esc(wf.title) + '</strong> <span class="muted mono">'
            + esc(wf.id) + '</span></div>';
        const actions = el('div', 'eto-actions');
        const btn = (label, fn) => {
            const b = el('button', 'btn btn-small', label);
            b.onclick = async () => { b.disabled = true; try { await fn(); await showDetail(container, workflowId); }
                catch (e) { EvoCodeApp.logConsole('error', 'ETO action failed: ' + (e.message || e)); b.disabled = false; } };
            actions.appendChild(b);
        };
        btn('Run', () => EvoCodeApi.post('/api/v1/eto/workflows/' + workflowId + '/run', {}));
        btn('Pause', () => EvoCodeApi.post('/api/v1/eto/workflows/' + workflowId + '/pause', {}));
        btn('Resume', () => EvoCodeApi.post('/api/v1/eto/workflows/' + workflowId + '/resume', {}));
        btn('Cancel', () => EvoCodeApi.post('/api/v1/eto/workflows/' + workflowId + '/cancel', {}));
        head.appendChild(actions);
        card.appendChild(head);
        const overview = el('div', 'eto-overview');
        overview.innerHTML = '<div>' + badge(wf.state) + ' stage <strong>' + esc(wf.stage)
            + '</strong> · completion <strong>' + esc(wf.completionStatus || '—')
            + '</strong> · cycle ' + esc(wf.cycle) + '</div>'
            + (wf.blocker ? '<div class="eto-warn">Blocker: ' + esc(wf.blocker) + '</div>' : '')
            + (wf.lastError ? '<div class="muted mono">Last error: ' + esc(wf.lastError) + '</div>' : '')
            + '<div class="muted">Assignment: ' + esc(wf.assignment) + '</div>';
        card.appendChild(overview);

        const clar = (wf.clarifications || []).filter((c) => c.blocking && c.status === 'OPEN');
        if (clar.length) {
            const box = el('div', 'eto-block eto-clarifications');
            box.appendChild(el('div', 'section-title', 'Clarification required'));
            clar.forEach((c) => {
                const row = el('div', 'eto-clarification');
                row.innerHTML = '<div><strong>Question:</strong> ' + esc(c.question) + '</div>'
                    + '<div class="muted">Reason: ' + esc(c.reason) + '</div>';
                const answer = el('input');
                answer.placeholder = 'Answer / approval (e.g., CPU fallback)';
                const submit = el('button', 'btn btn-small btn-primary', 'Answer & resume');
                submit.onclick = async () => {
                    submit.disabled = true;
                    try {
                        await EvoCodeApi.post('/api/v1/eto/workflows/' + workflowId
                            + '/clarifications/' + encodeURIComponent(c.id) + '/answer',
                            { answer: answer.value, autoRun: true });
                        await showDetail(container, workflowId);
                    } catch (e) { submit.disabled = false; EvoCodeApp.logConsole('error',
                        'Answer failed: ' + (e.message || e)); }
                };
                row.appendChild(answer); row.appendChild(submit);
                box.appendChild(row);
            });
            card.appendChild(box);
        }

        const progress = el('div', 'eto-overview eto-progress');
        const tasks = wf.tasksDetail || [];
        const tests = wf.tests || [];
        const reqs = wf.requirementsDetail || [];
        progress.innerHTML = '<strong>Requirements:</strong> ' + (reqs.filter(r =>
            r.classification === 'MANDATORY').length) + ' mandatory / ' + reqs.length + ' total · '
            + '<strong>Tasks:</strong> ' + tasks.filter(t => t.status === 'COMPLETED').length
            + ' completed / ' + tasks.length + ' · <strong>Tests:</strong> '
            + tests.filter(t => t.status === 'PASSED').length + ' passed / ' + tests.length
            + ' · <strong>Acceptance:</strong> '
            + (wf.acceptance || []).filter(a => a.status === 'PASSED').length + ' passed / '
            + (wf.acceptance || []).length;
        card.appendChild(progress);

        const section = (titleText, content) => {
            const s = el('div', 'eto-block');
            s.appendChild(el('div', 'section-title', titleText));
            s.appendChild(content);
            card.appendChild(s);
        };
        const reqTable = el('table'); reqTable.className = 'table';
        reqTable.innerHTML = '<thead><tr><th>ID</th><th>Classification</th><th>Requirement</th>'
            + '<th>Acceptance</th><th>Traceability</th></tr></thead><tbody>'
            + reqs.map(r => '<tr><td class="mono">' + esc(r.id) + '</td><td>' + esc(r.classification)
                + '</td><td>' + esc(r.description) + '</td><td>' + esc(r.acceptanceCriterion)
                + '</td><td class="mono">' + esc(r.traceability) + '</td></tr>').join('')
            + '</tbody>';
        section('Requirements', reqTable);

        const taskTable = el('table'); taskTable.className = 'table';
        taskTable.innerHTML = '<thead><tr><th>Task</th><th>Status</th><th>Deps</th><th>Reqs</th>'
            + '<th>Attempts</th><th>Evidence / error</th></tr></thead><tbody>'
            + tasks.map(t => '<tr><td><strong>' + esc(t.id) + '</strong> ' + esc(t.title)
                + '</td><td>' + badge(t.status) + '</td><td class="mono">' + esc((t.dependencies || []).join(', '))
                + '</td><td class="mono">' + esc((t.requirementIds || []).join(', '))
                + '</td><td>' + esc(t.attempts) + '</td><td>' + esc(t.error || t.evidence) + '</td></tr>').join('')
            + '</tbody>';
        section('Implementation task graph', taskTable);

        const testTable = el('table'); testTable.className = 'table';
        testTable.innerHTML = '<thead><tr><th>Test</th><th>Req</th><th>Task</th><th>Status</th>'
            + '<th>Command</th><th>Evidence</th></tr></thead><tbody>'
            + tests.map(t => '<tr><td class="mono">' + esc(t.id) + '</td><td>' + esc(t.requirementId)
                + '</td><td>' + esc(t.taskId) + '</td><td>' + badge(t.status) + '</td><td class="mono">'
                + esc(t.command) + '</td><td>' + esc(t.evidence) + '</td></tr>').join('')
            + '</tbody>';
        section('Verification and test plan', testTable);

        const accTable = el('table'); accTable.className = 'table';
        accTable.innerHTML = '<thead><tr><th>Criterion</th><th>Req</th><th>Mandatory</th>'
            + '<th>Status</th><th>Evidence</th></tr></thead><tbody>'
            + (wf.acceptance || []).map(a => '<tr><td>' + esc(a.criterion) + '</td><td>'
                + esc(a.requirementId) + '</td><td>' + esc(a.mandatory) + '</td><td>'
                + badge(a.status) + '</td><td>' + esc(a.evidence) + '</td></tr>').join('')
            + '</tbody>';
        section('Acceptance criteria', accTable);

        const resTable = el('table'); resTable.className = 'table';
        resTable.innerHTML = '<thead><tr><th>Resource</th><th>Task</th><th>Requested</th>'
            + '<th>Granted</th><th>State</th><th>Details</th></tr></thead><tbody>'
            + (wf.resourceLeases || []).map(l => '<tr><td>' + esc(l.resourceType) + '</td><td>'
                + esc(l.taskId) + '</td><td>' + esc(l.requested) + ' ' + esc(l.unit)
                + '</td><td>' + esc(l.granted) + ' ' + esc(l.unit) + '</td><td>'
                + badge(l.state) + '</td><td>' + esc(l.details) + '</td></tr>').join('')
            + '</tbody>';
        section('Resource leases', resTable);

        const reportPre = el('pre', 'eto-report', wf.report || '(no report yet)');
        section('Delivery report', reportPre);

        card.appendChild(el('details', 'eto-raw')).appendChild(el('summary', '', 'Raw discovery/plan JSON'));
        card.querySelector('.eto-raw').appendChild(el('pre', 'eto-report',
            JSON.stringify({ discovery: wf.discovery, plan: wf.plan, resourcePlan: wf.resourcePlan }, null, 2)));
        container.appendChild(card);

        const active = !["COMPLETED", "FAILED", "CANCELLED"].includes(wf.state);
        if (active && container.isConnected && currentWorkflow === workflowId) {
            pollTimer = setTimeout(() => {
                if (container.isConnected && currentWorkflow === workflowId) {
                    showDetail(container, workflowId);
                }
            }, 2500);
        }
    }

    return { render };
})();
