/**
 * EvoCodeMonitor — LLM Runtime & Provider Monitor (local + cloud).
 *
 * Renders three provider cards (ENR Native, Ollama, DeepSeek/OpenAI-compatible) from the
 * real `/api/v1/runtimes` status. Every displayed status, model and metric comes from the
 * backend or from a real inference request; nothing is fabricated. A loaded model is
 * explicitly distinguished from a model that actually produced tokens.
 */
window.EvoCodeMonitor = (function () {

    const TEST_PROMPT = 'Reply with exactly: ENR_NATIVE_OK';

    function el(tag, className, text) {
        const node = document.createElement(tag);
        if (className) { node.className = className; }
        if (text !== undefined) { node.textContent = text; }
        return node;
    }

    function sectionTitle(text) {
        const node = el('div', 'section-title', text);
        return node;
    }

    function runtimeStatus(runtime) {
        const status = runtime.status || {};
        if (status.reachable === false || status.healthy === false) {
            return { kind: 'offline', label: runtime.enabled === false ? 'DISABLED' : 'OFFLINE' };
        }
        if (status.reachable === true && status.healthy === true) {
            return { kind: 'online', label: 'ONLINE' };
        }
        return { kind: 'unknown', label: 'UNKNOWN' };
    }

    function badge(text, kind) {
        const node = el('span', 'monitor-badge monitor-badge-' + kind, text);
        return node;
    }

    function statusDot(kind) {
        const node = el('span', 'monitor-dot monitor-dot-' + kind, '●');
        return node;
    }

    async function render(container) {
        container.innerHTML = '';
        container.classList.add('monitor-view');

        container.appendChild(sectionTitle('LLM Runtime & Provider Monitor'));

        const refreshed = el('div', 'monitor-subtitle', 'Loading provider status…');
        container.appendChild(refreshed);

        const selector = el('div', 'monitor-selector');
        selector.appendChild(el('span', 'monitor-selector-label', 'Select provider:'));
        container.appendChild(selector);

        const cards = el('div', 'monitor-cards');
        container.appendChild(cards);

        let runtimes = null;
        try {
            runtimes = await EvoCodeApi.get('/api/v1/runtimes');
        } catch (e) {
            refreshed.textContent = 'Backend unreachable — status UNKNOWN.';
            refreshed.className = 'monitor-subtitle monitor-error';
            cards.appendChild(el('div', 'warning-box',
                'Cannot reach the EVO-Code backend: ' + (e.message || e)));
            return;
        }

        const all = (runtimes || []);
        const enr = all.filter((runtime) => runtime.type === 'enr');
        const ollama = all.filter((runtime) => runtime.type === 'ollama');
        const cloud = all.filter((runtime) => runtime.type === 'openai');

        refreshed.textContent = 'Last refresh: ' + new Date().toLocaleTimeString();

        const groups = [
            { key: 'enr', label: 'ENR Native', local: true, list: enr },
            { key: 'ollama', label: 'Ollama', local: true, list: ollama },
            { key: 'openai', label: 'Cloud / DeepSeek', local: false, list: cloud }
        ];

        for (const group of groups) {
            selector.appendChild(selectorButton(group, runtimes));
            if (group.list.length === 0) {
                cards.appendChild(emptyCard(group, runtimes));
            } else {
                for (const runtime of group.list) {
                    cards.appendChild(await providerCard(runtime, group));
                }
            }
        }

        cards.appendChild(comparisonTable(all));
    }

    function selectorButton(group, runtimes) {
        const button = el('button', 'btn btn-small', group.label);
        button.title = 'Use ' + group.label + ' in the top-bar provider selector';
        button.onclick = () => {
            const runtime = (runtimes || []).find((runtime) =>
                (group.key === 'openai' ? runtime.type === 'openai' : runtime.type === group.key));
            if (!runtime) {
                EvoCodeApp.logConsole('warning', group.label + ' is not configured.');
                return;
            }
            if (EvoCodeApp.switchRuntime) {
                EvoCodeApp.switchRuntime(runtime.id);
            }
        };
        return button;
    }

    function emptyCard(group) {
        const card = el('div', 'monitor-card');
        card.appendChild(providerHeader(group.label, group.local, 'UNAVAILABLE', 'unavailable'));
        card.appendChild(el('div', 'monitor-row', 'No ' + group.label + ' runtime is configured.'));
        return card;
    }

    async function providerCard(runtime, group) {
        const status = runtimeStatus(runtime);
        const card = el('div', 'monitor-card');
        card.appendChild(providerHeader(runtime.name || runtime.id, group.local,
            status.label, status.kind));

        const meta = el('div', 'monitor-meta');
        meta.appendChild(el('div', 'monitor-row', 'Endpoint: ' + (runtime.endpoint || '')));
        meta.appendChild(el('div', 'monitor-row', 'Status: '
            + ((runtime.status && runtime.status.message) || '—')));
        meta.appendChild(el('div', 'monitor-row', 'Models: '
            + (runtime.modelCount != null ? runtime.modelCount + ' published' : '?')));
        card.appendChild(meta);

        const controls = el('div', 'monitor-controls');
        const modelSelect = el('select', 'monitor-model');
        modelSelect.disabled = true;
        const placeholder = new Option('(load models…)', '');
        modelSelect.appendChild(placeholder);
        controls.appendChild(modelSelect);
        card.appendChild(controls);

        const actions = el('div', 'monitor-actions');
        const select = el('button', 'btn btn-small', 'Select');
        select.onclick = () => EvoCodeApp.switchRuntime(runtime.id);
        actions.appendChild(select);

        if (runtime.type === 'enr') {
            const load = el('button', 'btn btn-small', 'Load');
            load.onclick = () => modelOp(runtime, modelSelect.value, 'load', card);
            const unload = el('button', 'btn btn-small', 'Unload');
            unload.onclick = () => modelOp(runtime, modelSelect.value, 'unload', card);
            actions.appendChild(load);
            actions.appendChild(unload);
        }

        const run = el('button', 'btn btn-small btn-primary', 'Run test prompt');
        run.onclick = () => runTest(card, runtime, modelSelect.value);
        actions.appendChild(run);
        card.appendChild(actions);

        const testArea = el('div', 'monitor-test');
        card.appendChild(testArea);

        const resultRow = el('div', 'monitor-result', 'Last inference: —');
        card.appendChild(resultRow);

        loadModels(runtime, modelSelect, placeholder);
        return card;
    }

    function providerHeader(name, local, statusLabel, statusKind) {
        const head = el('div', 'monitor-card-head');
        head.appendChild(badge(local ? 'LOCAL' : 'CLOUD', local ? 'local' : 'cloud'));
        head.appendChild(el('span', 'monitor-name', name));
        head.appendChild(statusDot(statusKind));
        head.appendChild(el('span', 'monitor-status', statusLabel));
        return head;
    }

    async function loadModels(runtime, modelSelect, placeholder) {
        try {
            const models = await EvoCodeApi.get('/api/v1/runtimes/' + runtime.id + '/models');
            modelSelect.innerHTML = '';
            const list = (models || []).filter((m) => m.available !== false);
            if (!list.length) {
                modelSelect.appendChild(new Option('(no models)', ''));
            } else {
                list.forEach((m) => modelSelect.appendChild(
                    new Option(m.id + (m.loaded ? ' ●' : ''), m.id)));
            }
        } catch (e) {
            modelSelect.innerHTML = '';
            modelSelect.appendChild(new Option('(unavailable)', ''));
        }
        modelSelect.disabled = false;
    }

    function modelOp(runtime, modelId, op, card) {
        if (!modelId) {
            card.querySelector('.monitor-test').textContent = 'Select a model first.';
            return;
        }
        EvoCodeApi.post('/api/v1/runtimes/' + runtime.id + '/models/' + modelId + '/' + op, {})
            .then(() => {
                card.querySelector('.monitor-test').textContent =
                    modelId + ' ' + op + ' requested.';
            })
            .catch((e) => {
                card.querySelector('.monitor-test').textContent =
                    'Failed to ' + op + ': ' + (e.message || e);
            });
    }

    async function runTest(card, runtime, modelId) {
        const testArea = card.querySelector('.monitor-test');
        const resultRow = card.querySelector('.monitor-result');
        if (!modelId) {
            testArea.textContent = 'Select a model first.';
            return;
        }
        testArea.innerHTML = '<span class="mono">streaming…</span>';
        resultRow.textContent = 'Last inference: streaming…';
        const started = performance.now();
        let firstTokenAt = null;
        let tokens = 0;
        let content = '';
        let promptTokens = 0;
        let completionTokens = 0;
        let finish = '';
        try {
            const response = await fetch(EvoCodeApi.base + '/api/v1/inference/chat/stream', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ runtimeId: runtime.id, model: modelId,
                    text: TEST_PROMPT, messages: [] })
            });
            if (!response.ok) {
                const payload = await response.json().catch(() => null);
                throw new Error((payload && payload.message) || ('HTTP ' + response.status));
            }
            const reader = response.body.getReader();
            const decoder = new TextDecoder();
            let buffer = '';
            for (;;) {
                const { done, value } = await reader.read();
                if (done) { break; }
                buffer += decoder.decode(value || new Uint8Array(), { stream: true });
                let index;
                while ((index = buffer.indexOf('\n\n')) >= 0) {
                    const frame = buffer.slice(0, index);
                    buffer = buffer.slice(index + 2);
                    let event = '';
                    let data = '';
                    for (const line of frame.split('\n')) {
                        if (line.startsWith('event:')) { event = line.slice(6).trim(); }
                        else if (line.startsWith('data:')) { data += (data ? '\n' : '') + line.slice(5).trim(); }
                    }
                    if (!data) { continue; }
                    let payload;
                    try { payload = JSON.parse(data); } catch (e) { continue; }
                    if (typeof payload.token === 'string') {
                        if (firstTokenAt == null) { firstTokenAt = performance.now(); }
                        tokens++;
                        content += payload.token;
                    } else if (event === 'done') {
                        promptTokens = payload.promptTokens || 0;
                        completionTokens = payload.completionTokens || 0;
                        finish = payload.finishReason || '';
                    } else if (event === 'error') {
                        throw new Error(payload.message || 'inference failed');
                    }
                }
            }
            const total = Math.round(performance.now() - started);
            const first = firstTokenAt == null ? null : Math.round(firstTokenAt - started);
            const tps = total > 0 ? (completionTokens / (total / 1000)).toFixed(1) : '—';
            testArea.innerHTML = '<div class="mono">' + escapeHtml(content.trim()
                || '(no content)') + '</div>';
            resultRow.textContent = 'Last inference: ' + (content.trim() ? 'OK' : 'EMPTY')
                + ' · first-token ' + (first == null ? '—' : first + ' ms')
                + ' · ' + completionTokens + ' tokens · ' + tps + ' tok/s · '
                + total + ' ms · prompt ' + promptTokens + ' · finish ' + finish;
            resultRow.className = 'monitor-result'
                + (content.trim() ? ' monitor-result-ok' : ' monitor-result-warn');
        } catch (e) {
            testArea.innerHTML = '<span class="mono monitor-error">⚠ '
                + escapeHtml(e.message || String(e)) + '</span>';
            resultRow.textContent = 'Last inference: ERROR — ' + (e.message || e);
            resultRow.className = 'monitor-result monitor-result-err';
        }
    }

    function comparisonTable(runtimes) {
        const wrap = el('div', 'monitor-compare');
        wrap.appendChild(sectionTitle('Local vs Cloud comparison'));
        const table = el('table', 'monitor-table');
        const head = el('tr');
        ['Provider', 'Type', 'Model', 'Availability', 'Models', 'Status'].forEach((h) =>
            head.appendChild(el('th', null, h)));
        table.appendChild(head);
        for (const runtime of runtimes) {
            const status = runtimeStatus(runtime);
            const row = el('tr');
            row.appendChild(el('td', null, runtime.name || runtime.id));
            row.appendChild(el('td', null, runtime.type === 'openai' ? 'Cloud'
                : 'Local'));
            row.appendChild(el('td', null, runtime.default ? 'default' : ''));
            row.appendChild(el('td', null, status.label));
            row.appendChild(el('td', null, String(runtime.modelCount != null
                ? runtime.modelCount : '?')));
            row.appendChild(el('td', null,
                (runtime.status && runtime.status.message) || '—'));
            table.appendChild(row);
        }
        wrap.appendChild(table);
        return wrap;
    }

    function escapeHtml(value) {
        return String(value == null ? '' : value)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
    }

    return { render: render };
})();
