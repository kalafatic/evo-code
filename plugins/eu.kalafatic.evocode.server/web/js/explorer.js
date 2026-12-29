/**
 * Workspace / repository / file explorer — professional navigator.
 *
 * Backend-authoritative: every node comes from the tree endpoint; the frontend keeps
 * no project records of its own. Adds a navigator toolbar (refresh, expand/collapse
 * all, live search, filter, sort) while preserving the existing tree, file opening and
 * Java-tool context actions.
 */
window.EvoCodeExplorer = (function () {
    let root = null;
    const expanded = new Set();

    // Navigator view state (persisted across renders, not restarts).
    let allWorkspaces = [];
    let query = '';
    let filter = 'all'; // all | with-repos | empty
    let sort = 'name'; // name | recent
    let searchTimer = null;
    let selection = null;
    const nodeIndex = new Map();

    async function render(container) {
        root = container;
        const sel = getSelection();
        if (sel) {
            sel.clear();
            sel.setContainer(root);
        }
        container.innerHTML = '';
        const loading = document.createElement('div');
        loading.className = 'empty-note';
        loading.style.padding = '10px';
        loading.textContent = 'Loading workspaces…';
        container.appendChild(loading);
        try {
            allWorkspaces = await EvoCodeApi.get('/api/v1/workspaces');
            paint();
        } catch (e) {
            container.innerHTML = '';
            const error = document.createElement('div');
            error.className = 'warning-box';
            error.textContent = 'Workspaces could not be loaded.';
            container.appendChild(error);
            const detail = document.createElement('div');
            detail.className = 'muted mono';
            detail.style.padding = '6px 10px';
            detail.textContent = e.status ? 'HTTP ' + e.status : e.message;
            container.appendChild(detail);
            const retry = document.createElement('button');
            retry.className = 'btn';
            retry.style.margin = '6px 10px';
            retry.textContent = 'Retry';
            retry.onclick = () => render(container);
            container.appendChild(retry);
            const conn = document.createElement('button');
            conn.className = 'btn';
            conn.textContent = 'Connection details';
            conn.onclick = () => EvoCodeApp.openModal('connection-details');
            container.appendChild(conn);
            EvoCodeApp.reportError('list workspaces', e);
        }
    }

    // ---- navigator toolbar ----
    function toolbar() {
        const bar = document.createElement('div');
        bar.className = 'nav-toolbar';

        const search = document.createElement('input');
        search.type = 'search';
        search.className = 'nav-search';
        search.placeholder = 'Search workspaces and repositories…';
        search.value = query;
        search.title = 'Filter the navigator by workspace or repository name';
        search.addEventListener('input', () => {
            clearTimeout(searchTimer);
            searchTimer = setTimeout(() => {
                query = search.value.trim();
                paint();
            }, 180); // debounce: no per-keystroke re-render
        });
        bar.appendChild(search);

        bar.appendChild(select(['all', 'All workspaces', 'with-repos',
            'With repositories', 'empty', 'Empty'], filter, (value) => {
            filter = value;
            paint();
        }, 'Filter'));

        bar.appendChild(select(['name', 'Name (A–Z)', 'recent', 'Recently created'],
            sort, (value) => {
                sort = value;
                paint();
            }, 'Sort'));

        const refresh = iconButton('⟳', 'Refresh', () => render(root));
        const expand = iconButton('⊞', 'Expand all', () => {
            for (const ws of allWorkspaces) { expanded.add('ws:' + ws.id); }
            paint();
        });
        const collapse = iconButton('⊟', 'Collapse all', () => {
            expanded.clear();
            paint();
        });
        const create = iconButton('+', 'New workspace', () => EvoCodeApp.openModal('new-workspace'));
        bar.appendChild(create);
        const addRepo = document.createElement('button');
        addRepo.className = 'nav-icon-btn';
        addRepo.textContent = 'Add repo';
        addRepo.title = 'Add a project folder as a repository to the active workspace';
        addRepo.onclick = () => {
            const ws = allWorkspaces.find((w) => w.id === (EvoCodeApp.getWorkspaceContext
                && EvoCodeApp.getWorkspaceContext().workspaceId))
                || allWorkspaces[0];
            if (ws) {
                EvoCodeApp.openAddRepositoryModal({ workspaceId: ws.id });
            } else {
                EvoCodeApp.openModal('new-workspace');
            }
        };
        bar.appendChild(addRepo);
        bar.appendChild(expand);
        bar.appendChild(collapse);
        bar.appendChild(refresh);
        return bar;
    }

    function select(values, current, onChange, title) {
        // values: [value0, label0, value1, label1, ...]
        const el = document.createElement('select');
        el.className = 'nav-select';
        el.title = title || '';
        for (let i = 0; i < values.length; i += 2) {
            const option = document.createElement('option');
            option.value = values[i];
            option.textContent = values[i + 1];
            el.appendChild(option);
        }
        el.value = current;
        el.onchange = () => onChange(el.value);
        return el;
    }

    function iconButton(glyph, title, action) {
        const button = document.createElement('button');
        button.className = 'nav-icon-btn';
        button.textContent = glyph;
        button.title = title;
        button.onclick = action;
        return button;
    }

    function visibleWorkspaces() {
        const q = query.toLowerCase();
        let list = allWorkspaces.filter((ws) => {
            if (filter === 'with-repos' && (!ws.repositories || !ws.repositories.length)) {
                return false;
            }
            if (filter === 'empty' && ws.repositories && ws.repositories.length) {
                return false;
            }
            if (!q) { return true; }
            if (String(ws.name).toLowerCase().includes(q)) { return true; }
            return (ws.repositories || []).some((repo) =>
                String(repo.name).toLowerCase().includes(q));
        });
        list = list.slice().sort((a, b) => {
            if (sort === 'recent') {
                return String(b.createdAt || '').localeCompare(String(a.createdAt || ''));
            }
            return String(a.name).localeCompare(String(b.name));
        });
        return list;
    }

    async function paint() {
        root.innerHTML = '';
        nodeIndex.clear();
        root.appendChild(toolbar());

        if (!allWorkspaces.length) {
            const empty = document.createElement('div');
            empty.className = 'empty-note';
            empty.style.padding = '10px';
            empty.textContent = 'No workspaces. Create one via the toolbar.';
            root.appendChild(empty);
            const create = document.createElement('button');
            create.className = 'btn';
            create.textContent = 'Create workspace';
            create.onclick = () => EvoCodeApp.openModal('new-workspace');
            root.appendChild(create);
            return;
        }

        const visible = visibleWorkspaces();
        if (!visible.length) {
            const none = document.createElement('div');
            none.className = 'empty-note';
            none.style.padding = '10px';
            none.textContent = query || filter !== 'all'
                ? 'No matches for the current search/filter.'
                : 'No workspaces.';
            root.appendChild(none);
            if (query || filter !== 'all') {
                const clear = document.createElement('button');
                clear.className = 'btn';
                clear.style.margin = '6px 10px';
                clear.textContent = 'Clear search and filters';
                clear.onclick = () => {
                    query = '';
                    filter = 'all';
                    paint();
                };
                root.appendChild(clear);
            }
            return;
        }

        const ul = document.createElement('ul');
        ul.className = 'tree';
        for (const workspace of visible) {
            ul.appendChild(await workspaceNode(workspace));
        }
        root.appendChild(ul);
        const sel = getSelection();
        if (sel) {
            sel.retain(Array.from(nodeIndex.keys()));
            sel.setContainer(root);
        }
    }

    function getSelection() {
        if (!selection && window.EvoCodeApp && EvoCodeApp.createMultiSelection) {
            selection = EvoCodeApp.createMultiSelection({
                rowSelector: '.tree-item.selectable'
            });
        }
        return selection;
    }

    function nodeKey(type, workspaceId, repositoryId) {
        return type === 'repo'
            ? 'repo:' + workspaceId + ':' + repositoryId
            : 'ws:' + workspaceId;
    }

    function registerNode(key, entry, item) {
        nodeIndex.set(key, entry);
        item.classList.add('selectable');
        item.setAttribute('data-select-key', key);
    }

    function selectedEntries(keys) {
        const workspaces = new Map();
        const repositories = new Map();
        for (const key of keys || []) {
            const entry = nodeIndex.get(key);
            if (!entry) { continue; }
            if (entry.type === 'workspace') {
                workspaces.set(entry.workspace.id, entry.workspace);
            } else if (entry.type === 'repository') {
                const id = entry.workspace.id + ':' + entry.repository.id;
                repositories.set(id, entry);
            }
        }
        return {
            workspaces: Array.from(workspaces.values()),
            repositories: Array.from(repositories.values())
        };
    }

    function showSelectionMenu(event, keys, currentKey) {
        if (keys.length <= 1) {
            const entry = nodeIndex.get(currentKey);
            if (!entry) { return; }
            if (entry.type === 'workspace') {
                showWorkspaceMenu(event, entry.workspace);
            } else if (entry.type === 'repository') {
                showRepositoryMenu(event, entry.workspace, entry.repository);
            }
            return;
        }
        const grouped = selectedEntries(keys);
        const items = [];
        if (grouped.workspaces.length) {
            const count = grouped.workspaces.length;
            items.push({
                label: 'Remove ' + count + (count === 1 ? ' workspace' : ' workspaces') + '…',
                danger: true,
                action: () => EvoCodeApp.openModal('remove-workspace',
                    { workspaces: grouped.workspaces })
            });
        }
        if (grouped.repositories.length) {
            const count = grouped.repositories.length;
            items.push({
                label: 'Remove ' + count + (count === 1 ? ' repository' : ' repositories') + '…',
                danger: true,
                action: () => EvoCodeApp.openModal('remove-repository', {
                    repositories: grouped.repositories.map((entry) => ({
                        workspaceId: entry.workspace.id,
                        workspaceName: entry.workspace.name,
                        repositoryId: entry.repository.id,
                        name: entry.repository.name
                    }))
                })
            });
        }
        if (items.length) { items.push('-'); }
        items.push({ label: 'Clear selection', action: () => {
            const sel = getSelection();
            if (sel) { sel.clear(); }
        } });
        items.push({ label: 'Refresh', action: () => render(root) });
        EvoCodeApp.showContextMenu(event, items);
    }

    function showWorkspaceMenu(event, workspace) {
        EvoCodeApp.showContextMenu(event, [
            { label: 'New workspace…', action: () => EvoCodeApp.openModal('new-workspace') },
            { label: 'Add repository…', action: () => EvoCodeApp.openAddRepositoryModal({ workspaceId: workspace.id }) },
            { label: 'Edit workspace…', action: () => EvoCodeApp.openModal('edit-workspace', { workspace: workspace }) },
            { label: 'Remove workspace…', danger: true, action: () => EvoCodeApp.openModal('remove-workspace', { workspace: workspace, workspaces: [workspace] }) },
            { label: 'CLEAN…', action: () => window.EvoCodeClean.open('PROJECTS', () => render(root)) },
            '-',
            { label: 'Refresh', action: () => render(root) },
            { label: 'Use as active workspace', action: () => EvoCodeApp.openWorkspace(workspace) },
            { label: 'Open workspace', action: () => EvoCodeApp.openWorkspace(workspace) },
            '-',
            { label: 'Expand', action: () => { expanded.add('ws:' + workspace.id); paint(); } },
            { label: 'Collapse', action: () => { expanded.delete('ws:' + workspace.id); paint(); } }
        ]);
    }

    function showRepositoryMenu(event, workspace, repository) {
        EvoCodeApp.showContextMenu(event, [
            {
                label: 'Remove repository…', danger: true,
                action: () => EvoCodeApp.openModal('remove-repository', {
                    repositories: [{
                        workspaceId: workspace.id,
                        workspaceName: workspace.name,
                        repositoryId: repository.id,
                        name: repository.name
                    }]
                })
            },
            '-',
            { label: 'Refresh', action: () => render(root) },
            { label: 'CLEAN…', action: () => window.EvoCodeClean.open('REPOSITORIES', () => render(root)) },
            {
                label: 'Open in editor tree', action: () => {
                    EvoCodeApp.openTab('files:' + workspace.id, 'Files — ' + repository.name,
                        () => EvoCodeExplorer.renderFileTree(workspace));
                }
            }
        ]);
    }

    function addWorkspaceRendered(workspace) {
        return workspaceNode(workspace);
    }

    function highlight(text) {
        const safe = escapeHtml(text);
        if (!query) { return safe; }
        try {
            const pattern = new RegExp('(' + query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
                + ')', 'ig');
            return safe.replace(pattern, '<mark>$1</mark>');
        } catch (e) {
            return safe;
        }
    }

    async function workspaceNode(workspace) {
        const li = document.createElement('li');
        const item = document.createElement('div');
        item.className = 'tree-item';
        const open = expanded.has('ws:' + workspace.id);
        item.innerHTML = '<span class="tree-icon dir">' + (open ? '▾' : '▸') + '</span>'
            + '<span class="nav-label">' + highlight(workspace.name) + '</span>'
            + '<span class="muted mono nav-meta">'
            + workspace.repositories.length + ' repo(s)</span>';
        const key = nodeKey('workspace', workspace.id);
        registerNode(key, { type: 'workspace', workspace: workspace }, item);
        item.onclick = (event) => {
            const sel = getSelection();
            const result = sel ? sel.click(event, key) : { multi: false };
            if (result.multi) { return; }
            toggle(key);
        };
        item.oncontextmenu = (event) => {
            const sel = getSelection();
            const keys = sel ? sel.context(event, key) : [key];
            showSelectionMenu(event, keys, key);
        };
        li.appendChild(item);
        if (open) {
            const children = document.createElement('ul');
            for (const repo of workspace.repositories) {
                children.appendChild(await repositoryNode(workspace, repo));
            }
            li.appendChild(children);
        }
        return li;
    }

    async function repositoryNode(workspace, repository) {
        const li = document.createElement('li');
        const item = document.createElement('div');
        item.className = 'tree-item';
        const readonly = repository.accessPolicy === 'READ_ONLY'
            ? ' <span class="badge" title="read only">RO</span>' : '';
        const open = expanded.has('repo:' + workspace.id + ':' + repository.id);
        item.innerHTML = '<span class="tree-icon dir">' + (open ? '▾' : '▸') + '</span>'
            + '<span class="mono nav-label">' + highlight(repository.name) + '</span>' + readonly;
        const key = nodeKey('repo', workspace.id, repository.id);
        registerNode(key, { type: 'repository', workspace: workspace,
            repository: repository }, item);
        item.onclick = (event) => {
            const sel = getSelection();
            const result = sel ? sel.click(event, key) : { multi: false };
            if (result.multi) { return; }
            toggle(key);
        };
        item.oncontextmenu = (event) => {
            const sel = getSelection();
            const keys = sel ? sel.context(event, key) : [key];
            showSelectionMenu(event, keys, key);
        };
        li.appendChild(item);
        if (open) {
            li.appendChild(await fileTreeRoot(workspace, repository.name));
        }
        return li;
    }

    function toggle(key) {
        if (expanded.has(key)) { expanded.delete(key); } else { expanded.add(key); }
        paint();
    }

    async function fileTreeRoot(workspace, repositoryName) {
        const li = document.createElement('li');
        li.appendChild(await renderTreeLevel(workspace, '', repositoryName));
        return li;
    }

    function copyPaths(paths) {
        const text = paths.filter(Boolean).join('\n');
        if (!text) { return; }
        navigator.clipboard.writeText(text).then(() =>
            EvoCodeApp.logConsole('info', paths.length === 1
                ? 'Copied path: ' + text : 'Copied ' + paths.length + ' paths'))
            .catch((e) => EvoCodeApp.logConsole('error', 'copy failed: ' + e.message));
    }

    async function renderTreeLevel(workspace, path, repositoryName,
                                   selection, fileIndex) {
        const ul = document.createElement('ul');
        try {
            const q = '?depth=1' + (path ? '&path=' + encodeURIComponent(path) : '');
            const data = await EvoCodeApi.get('/api/v1/workspaces/' + workspace.id + '/tree' + q);
            for (const entry of data.entries || []) {
                const li = document.createElement('li');
                const item = document.createElement('div');
                item.className = 'tree-item';
                item.innerHTML = '<span class="tree-icon ' + (entry.type === 'dir' ? 'dir' : '') + '">'
                    + (entry.type === 'dir' ? '▸' : '·') + '</span>'
                    + '<span class="mono nav-label">' + escapeHtml(entry.name) + '</span>';
                const primary = () => {
                    if (entry.type === 'dir') {
                        toggleDir(li, workspace, entry.path, repositoryName,
                            selection, fileIndex);
                    } else {
                        openFile(workspace, entry.path, repositoryName);
                    }
                };
                if (selection && fileIndex) {
                    const key = 'file:' + repositoryName + ':' + entry.path;
                    item.classList.add('selectable');
                    item.setAttribute('data-select-key', key);
                    fileIndex.set(key, { workspace: workspace, path: entry.path,
                        repositoryName: repositoryName, entry: entry });
                    item.onclick = (event) => {
                        const clicked = selection.click(event, key);
                        if (clicked.multi) { return; }
                        primary();
                    };
                    item.oncontextmenu = (event) => {
                        const keys = selection.context(event, key);
                        const selected = keys.map((k) => fileIndex.get(k))
                            .filter(Boolean);
                        const items = [];
                        if (selected.length > 1) {
                            items.push({
                                label: 'Copy ' + selected.length + ' paths',
                                action: () => copyPaths(selected.map((s) =>
                                    s.workspace.rootPath + '/' + s.path))
                            });
                        } else {
                            items.push({
                                label: 'View file',
                                action: () => openFile(workspace, entry.path,
                                    repositoryName)
                            });
                            items.push({
                                label: 'Copy path',
                                action: () => copyPaths([workspace.rootPath + '/'
                                    + entry.path])
                            });
                            items.push({
                                label: 'AST summary',
                                action: () => EvoCodeTooling.runJavaTool(
                                    'java_ast_summary', { path: entry.path })
                            });
                            items.push({
                                label: 'Analyze imports',
                                action: () => EvoCodeTooling.runJavaTool(
                                    'java_analyze_imports', { path: entry.path })
                            });
                            items.push({
                                label: 'Find references (type)',
                                action: () => EvoCodeTooling.runJavaTool(
                                    'java_find_references', {
                                        repository: repositoryName,
                                        kind: 'type',
                                        name: entry.name.replace(/\.java$/, '')
                                    })
                            });
                        }
                        EvoCodeApp.showContextMenu(event, items);
                    };
                } else {
                    item.onclick = primary;
                    item.oncontextmenu = (event) => {
                        EvoCodeApp.showContextMenu(event, [
                            { label: 'View file', action: () => openFile(workspace, entry.path, repositoryName) },
                            { label: 'AST summary', action: () => EvoCodeTooling.runJavaTool('java_ast_summary', { path: entry.path }) },
                            { label: 'Analyze imports', action: () => EvoCodeTooling.runJavaTool('java_analyze_imports', { path: entry.path }) },
                            { label: 'Find references (type)', action: () => EvoCodeTooling.runJavaTool('java_find_references', { repository: repositoryName, kind: 'type', name: entry.name.replace(/\.java$/, '') }) }
                        ]);
                    };
                }
                li.appendChild(item);
                ul.appendChild(li);
            }
        } catch (e) {
            EvoCodeApp.logConsole('error', 'tree: ' + e.message);
            if (!path && EvoCodeApp.openWorkspaceRootEditor
                && /root path|does not exist|not a folder|not a directory|cannot browse|permission/i
                    .test(e.message || '')) {
                EvoCodeApp.openWorkspaceRootEditor(workspace);
            }
        }
        return ul;
    }

    function toggleDir(li, workspace, path, repositoryName, selection, fileIndex) {
        const existing = li.querySelector('ul');
        if (existing) {
            existing.remove();
            return;
        }
        const child = document.createElement('ul');
        child.innerHTML = '<li><span class="muted">loading…</span></li>';
        li.appendChild(child);
        renderTreeLevel(workspace, path, repositoryName, selection, fileIndex)
            .then((level) => {
                child.replaceWith(level);
                if (selection) { selection.refresh(); }
            });
    }

    async function openFile(workspace, path, repositoryName) {
        try {
            const data = await EvoCodeApi.get('/api/v1/workspaces/' + workspace.id
                + '/files?path=' + encodeURIComponent(path));
            EvoCodeEditor.open(workspace, repositoryName, path, data.content);
        } catch (e) {
            EvoCodeApp.logConsole('error', 'file: ' + e.message);
        }
    }

    async function renderFileTree(workspace) {
        const container = document.createElement('div');
        container.className = 'flow';
        const selection = EvoCodeApp.createMultiSelection({
            rowSelector: '.tree-item.selectable'
        });
        const fileIndex = new Map();
        const toolbarEl = document.createElement('div');
        toolbarEl.className = 'toolbar';
        const refresh = document.createElement('button');
        refresh.className = 'btn btn-small';
        refresh.textContent = 'Refresh';
        refresh.onclick = () => {
            container.innerHTML = '';
            renderFileTree(workspace);
        };
        toolbarEl.appendChild(refresh);
        const use = document.createElement('button');
        use.className = 'btn btn-small';
        use.textContent = 'Use as active workspace';
        use.onclick = () => EvoCodeApp.openWorkspace(workspace);
        toolbarEl.appendChild(use);
        const addRepo = document.createElement('button');
        addRepo.className = 'btn btn-small';
        addRepo.textContent = '+ Add repository';
        addRepo.title = 'Connect a project folder to this workspace for sessions and chats';
        addRepo.onclick = () => EvoCodeApp.openAddRepositoryModal({ workspaceId: workspace.id });
        toolbarEl.appendChild(addRepo);
        container.appendChild(toolbarEl);
        selection.setContainer(container);
        if (!workspace.repositories || !workspace.repositories.length) {
            // A workspace may be created from a folder without repository metadata;
            // the tree endpoint is workspace-rooted, so render the root directly.
            const notice = document.createElement('div');
            notice.className = 'warning-box';
            notice.style.margin = '8px 10px';
            notice.textContent = 'No repositories are registered in this workspace yet. '
                + 'Add the project folder as a repository so sessions and chats can '
                + 'select it as their working project.';
            const setup = document.createElement('button');
            setup.className = 'btn btn-primary btn-small';
            setup.style.margin = '0 10px 8px';
            setup.textContent = '+ Add repository to ' + workspace.name;
            setup.onclick = () => EvoCodeApp.openAddRepositoryModal({ workspaceId: workspace.id });
            container.appendChild(notice);
            container.appendChild(setup);
            const section = document.createElement('div');
            section.className = 'section-title';
            section.textContent = workspace.name + ' (workspace root)';
            container.appendChild(section);
            container.appendChild(await renderTreeLevel(workspace, '', '',
                selection, fileIndex));
            selection.setContainer(container);
            return container;
        }
        for (const repo of workspace.repositories) {
            const section = document.createElement('div');
            section.className = 'section-title';
            section.textContent = repo.name;
            container.appendChild(section);
            container.appendChild(await renderTreeLevel(workspace, '', repo.name,
                selection, fileIndex));
        }
        selection.setContainer(container);
        return container;
    }

    function escapeHtml(text) {
        return String(text).replace(/&/g, '&amp;').replace(/</g, '&lt;')
            .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
    }

    return { render, renderFileTree, escapeHtml };
})();
