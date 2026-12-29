/**
 * EvoCodeChat — contextual engineering chat.
 *
 * The chat is a first-class workspace: users select text in any message, quote it,
 * attach a comment, queue files (picker, drag/drop, paste) and submit one structured
 * turn. The runtime/model selection is owned by the top bar; the chat reflects it.
 *
 * Backend contract (existing API, backward-compatible extension):
 *   POST /api/v1/inference/chat/stream
 *     { runtimeId, model, sessionId?, messages[], text,
 *       quotes[], comments[], attachments[{id}] }
 * The server assembles the canonical model-facing context and persists the structure
 * with the session, so source references survive reloads.
 */
window.EvoCodeChat = (function () {

    const MAX_ATTACHMENT_BYTES = 10 * 1024 * 1024;
    const CHAT_SESSION_KEY = 'evo-code.chat.session.v1';
    const SUPPORTED_EXTENSIONS = new Set([
        'java', 'kt', 'kts', 'groovy', 'scala', 'c', 'h', 'cpp', 'hpp', 'cc',
        'cs', 'py', 'rb', 'go', 'rs', 'js', 'mjs', 'cjs', 'ts', 'tsx', 'jsx',
        'json', 'yaml', 'yml', 'toml', 'xml', 'xsd', 'xsl', 'properties', 'conf',
        'ini', 'cfg', 'md', 'markdown', 'txt', 'text', 'log', 'csv', 'tsv', 'sql',
        'sh', 'bash', 'zsh', 'bat', 'ps1', 'gradle', 'pom', 'html', 'htm',
        'css', 'scss', 'less', 'svg', 'diff', 'patch', 'stacktrace', 'out', 'err',
        'png', 'jpg', 'jpeg', 'gif', 'webp', 'pdf'
    ]);

    function el(tag, className, text) {
        const node = document.createElement(tag);
        if (className) { node.className = className; }
        if (text !== undefined) { node.textContent = text; }
        return node;
    }

    function uid(prefix) {
        return prefix + '-' + Date.now().toString(36) + '-'
            + Math.random().toString(36).slice(2, 8);
    }

    function extensionOf(name) {
        const dot = String(name || '').lastIndexOf('.');
        return dot < 0 ? '' : String(name).slice(dot + 1).toLowerCase();
    }

    function formatBytes(bytes) {
        const value = Number(bytes) || 0;
        if (value < 1024) { return value + ' B'; }
        if (value < 1024 * 1024) { return (value / 1024).toFixed(1) + ' KB'; }
        return (value / (1024 * 1024)).toFixed(1) + ' MB';
    }

    function truncate(text, max) {
        const value = String(text == null ? '' : text);
        return value.length <= max ? value : value.slice(0, max) + '…';
    }

    function readChatSession() {
        try {
            const raw = localStorage.getItem(CHAT_SESSION_KEY);
            return raw ? JSON.parse(raw) : null;
        } catch (e) { return null; }
    }

    function saveChatSession(sessionId, workspaceId) {
        try {
            localStorage.setItem(CHAT_SESSION_KEY, JSON.stringify({
                sessionId: sessionId, workspaceId: workspaceId
            }));
        } catch (e) { /* storage unavailable */ }
    }

    function clearChatSession() {
        try { localStorage.removeItem(CHAT_SESSION_KEY); } catch (e) { /* ignore */ }
    }

    /** Builds one independent chat tab; returns the root Node (the tab renders this). */
    function render(options) {
        options = options || {};
        const tabId = options.tabId || null;
        const root = el('div', 'chat-view');

        // ---- session setup: workspace + repository ----
        const setup = el('div', 'chat-session-setup');
        const setupHead = el('div', 'chat-session-setup-head');
        setupHead.appendChild(el('span', 'chat-session-setup-title', 'Session setup'));
        const setupWorkspaceField = el('label', 'chat-session-setup-field');
        setupWorkspaceField.appendChild(el('span', 'chat-session-setup-label', 'Workspace'));
        const setupWorkspace = el('select', 'chat-session-setup-select');
        setupWorkspaceField.appendChild(setupWorkspace);
        const setupRepositoryField = el('label', 'chat-session-setup-field');
        setupRepositoryField.appendChild(el('span', 'chat-session-setup-label', 'Repository'));
        const setupRepository = el('select', 'chat-session-setup-select');
        setupRepositoryField.appendChild(setupRepository);
        setupHead.appendChild(setupWorkspaceField);
        setupHead.appendChild(setupRepositoryField);
        const setupActions = el('div', 'chat-session-setup-actions');
        const setupNewWorkspace = el('button', 'btn btn-small', '+ Workspace');
        setupNewWorkspace.type = 'button';
        setupNewWorkspace.title = 'Create a new workspace';
        const setupAddRepo = el('button', 'btn btn-small', '+ Repository');
        setupAddRepo.type = 'button';
        setupAddRepo.title = 'Add a project folder as a repository to the selected workspace';
        setupActions.appendChild(setupNewWorkspace);
        setupActions.appendChild(setupAddRepo);
        setupHead.appendChild(setupActions);
        const setupHint = el('div', 'chat-session-setup-hint', '');
        setup.appendChild(setupHead);
        setup.appendChild(setupHint);
        root.appendChild(setup);
        let lastSetup = {};

        function renderSetup() {
            const appApi = window.EvoCodeApp;
            const ctx = appApi && typeof appApi.getWorkspaceContext === 'function'
                ? appApi.getWorkspaceContext() : null;
            if (!ctx) {
                setup.hidden = true;
                return;
            }
            setup.hidden = false;
            const workspaces = ctx.workspaces || [];
            setupWorkspace.innerHTML = '';
            if (!workspaces.length) {
                setupWorkspace.appendChild(new Option('(no workspaces)', ''));
            } else {
                workspaces.forEach((ws) =>
                    setupWorkspace.appendChild(new Option(ws.name || ws.id, ws.id)));
                if (ctx.workspaceId) { setupWorkspace.value = ctx.workspaceId; }
            }
            const repos = ctx.repositories || [];
            setupRepository.innerHTML = '';
            if (!repos.length) {
                setupRepository.appendChild(new Option('＋ Browse & add repository…',
                    '__add_repository__'));
                setupRepository.value = '__add_repository__';
            } else {
                repos.forEach((repo) => {
                    const option = new Option(repo.name || repo.id, repo.id);
                    option.title = repo.localPath || '';
                    setupRepository.appendChild(option);
                });
                if (ctx.repositoryId) { setupRepository.value = ctx.repositoryId; }
                setupRepository.appendChild(new Option('＋ Browse & add repository…',
                    '__add_repository__'));
            }
            setupAddRepo.disabled = !ctx.workspaceId;
            const needsSetup = !ctx.workspaceId || !repos.length || !ctx.repositoryId;
            setup.classList.toggle('chat-session-setup--needs-setup', needsSetup);
            if (!ctx.workspaceId) {
                setupHint.textContent = 'No workspace selected. Create or choose a '
                    + 'workspace, then add the project folder as a repository.';
            } else if (!repos.length) {
                setupHint.textContent = 'Workspace "' + ctx.workspaceName
                    + '" has no repositories. Add a repository folder so this chat '
                    + 'works in the project and knows its context.';
            } else if (!ctx.repositoryId) {
                setupHint.textContent = 'Choose a repository to bind this chat to a project.';
            } else {
                const sessionText = chatSessionId
                    ? 'Session ' + truncate(chatSessionId, 12)
                    : 'Session created on first message';
                setupHint.textContent = 'Working in ' + ctx.repositoryName
                    + ' · workspace ' + ctx.workspaceName + ' · ' + sessionText;
            }
            lastSetup = ctx;
        }

        setupWorkspace.onchange = () => {
            if (!setupWorkspace.value || !window.EvoCodeApp
                    || typeof EvoCodeApp.selectWorkspaceById !== 'function') {
                return;
            }
            EvoCodeApp.selectWorkspaceById(setupWorkspace.value, { openTab: false });
            renderSetup();
        };
        setupRepository.onchange = () => {
            if (setupRepository.value === '__add_repository__') {
                if (window.EvoCodeApp && typeof EvoCodeApp.browseAndAddRepository === 'function') {
                    if (lastSetup.workspaceId) {
                        EvoCodeApp.browseAndAddRepository(lastSetup.workspaceId);
                    } else {
                        EvoCodeApp.openModal('new-workspace', { openTab: false });
                    }
                }
                renderSetup();
                return;
            }
            if (window.EvoCodeApp && typeof EvoCodeApp.selectRepositoryById === 'function') {
                EvoCodeApp.selectRepositoryById(setupRepository.value);
            }
            renderSetup();
        };
        setupNewWorkspace.onclick = () => {
            if (window.EvoCodeApp && typeof EvoCodeApp.openModal === 'function') {
                EvoCodeApp.openModal('new-workspace', { openTab: false });
            }
        };
        setupAddRepo.onclick = () => {
            if (!window.EvoCodeApp) { return; }
            if (!lastSetup.workspaceId) {
                if (typeof EvoCodeApp.openModal === 'function') {
                    EvoCodeApp.openModal('new-workspace', { openTab: false });
                }
                return;
            }
            if (typeof EvoCodeApp.openAddRepositoryModal === 'function') {
                EvoCodeApp.openAddRepositoryModal({ workspaceId: lastSetup.workspaceId });
            }
        };

        // The top bar owns navigation and runtime/model selection; the chat view starts
        // directly with the transcript (no redundant header row).

        // ---- transcript ----
        const transcript = el('div', 'chat-transcript');
        const welcome = el('div', 'chat-welcome');
        const welcomeIcon = el('div', 'chat-welcome-icon');
        welcomeIcon.innerHTML = '<svg class="evo-icon evo-icon-lg" viewBox="0 0 24 24" '
            + 'aria-hidden="true"><path d="M4 7l8-4 8 4-8 4-8-4z"></path>'
            + '<path d="M4 12l8 4 8-4"></path><path d="M4 17l8 4 8-4"></path></svg>';
        welcome.appendChild(welcomeIcon);
        welcome.appendChild(el('div', 'chat-welcome-title', 'What would you like to build?'));
        welcome.appendChild(el('div', 'chat-welcome-sub',
            'Choose a workspace and repository in Session setup above, then ask about '
            + 'the project. Select any text in a response to quote or comment on it.'));
        const examples = el('div', 'chat-examples');
        ['Explain what this project does',
            'Write a Java method that reverses a string',
            'Suggest a unit test for Calculator.add',
            'Why might my build fail?'].forEach((text) => {
            const chip = el('button', 'chat-chip', text);
            chip.type = 'button';
            chip.onclick = () => {
                composer.value = text;
                composer.focus();
            };
            examples.appendChild(chip);
        });
        welcome.appendChild(examples);
        transcript.appendChild(welcome);
        root.appendChild(transcript);

        // ---- pending contextual input (bounded-height, scrollable) ----
        const contextArea = el('div', 'chat-context-area');
        contextArea.hidden = true;
        const contextHead = el('div', 'chat-context-head');
        const contextTitle = el('span', 'chat-context-title', 'Context to submit');
        const contextCount = el('span', 'chat-context-count', '');
        const contextClear = el('button', 'chat-context-clear', 'Clear all');
        contextClear.type = 'button';
        contextHead.appendChild(contextTitle);
        contextHead.appendChild(contextCount);
        contextHead.appendChild(contextClear);
        const contextList = el('div', 'chat-context-list');
        contextArea.appendChild(contextHead);
        contextArea.appendChild(contextList);

        // ---- composer / input panel ----
        const composerWrap = el('div', 'evo-composer chat-composer');
        const composerBox = el('div', 'evo-composer-box');
        const composer = el('textarea', 'chat-composer');
        composer.rows = 2;
        composer.placeholder = 'Ask EVO-Code anything — select response text to quote or '
            + 'comment, drop files, or paste an image…';
        composerBox.appendChild(composer);

        const bar = el('div', 'evo-composer-bar');
        const actions = el('div', 'evo-composer-actions');
        const attachBtn = el('button', 'btn btn-small btn-ghost composer-tool');
        attachBtn.type = 'button';
        attachBtn.title = 'Attach files (or drag and drop them onto the composer)';
        attachBtn.innerHTML = '<svg class="evo-icon evo-icon-sm" viewBox="0 0 24 24" '
            + 'aria-hidden="true"><path d="M21.4 11.1l-8.5 8.5a5.5 5.5 0 0 1-7.8-7.8'
            + 'l8.5-8.5a3.7 3.7 0 0 1 5.2 5.2l-8.5 8.5a1.8 1.8 0 0 1-2.6-2.6l7.8-7.8">'
            + '</path></svg><span>Attach</span>';
        const fileInput = el('input', 'chat-file-input');
        fileInput.type = 'file';
        fileInput.multiple = true;
        fileInput.hidden = true;
        const clearBtn = el('button', 'btn btn-small btn-ghost composer-tool');
        clearBtn.type = 'button';
        clearBtn.title = 'Open a new chat in a new tab (the current chat stays open)';
        clearBtn.innerHTML = '<svg class="evo-icon evo-icon-sm" viewBox="0 0 24 24" '
            + 'aria-hidden="true"><path d="M12 5v14M5 12h14"></path></svg>'
            + '<span>New chat</span>';
        actions.appendChild(attachBtn);
        actions.appendChild(fileInput);
        actions.appendChild(clearBtn);

        const right = el('div', 'evo-composer-right');
        const stopBtn = el('button', 'btn btn-small btn-danger composer-stop');
        stopBtn.type = 'button';
        stopBtn.disabled = true;
        stopBtn.innerHTML = '<svg class="evo-icon evo-icon-sm" viewBox="0 0 24 24" '
            + 'aria-hidden="true"><rect x="6" y="6" width="12" height="12" rx="1"></rect>'
            + '</svg><span>Stop</span>';
        const sendBtn = el('button', 'btn btn-small btn-primary composer-send');
        sendBtn.type = 'button';
        sendBtn.innerHTML = '<svg class="evo-icon evo-icon-sm" viewBox="0 0 24 24" '
            + 'aria-hidden="true"><path d="M22 2L11 13"></path>'
            + '<path d="M22 2l-7 20-4-9-9-4z"></path></svg><span>Send</span>';
        right.appendChild(stopBtn);
        right.appendChild(sendBtn);

        bar.appendChild(actions);
        bar.appendChild(right);
        composerBox.appendChild(bar);
        composerBox.appendChild(el('div', 'evo-composer-hint',
            'Enter to send · Shift+Enter for newline · select text for quote/comment'));
        composerWrap.appendChild(composerBox);

        // Output/input panels are separated by a persisted resize sash.
        const inputDock = el('div', 'chat-input-dock');
        inputDock.appendChild(contextArea);
        inputDock.appendChild(composerWrap);
        root.appendChild(inputDock);
        if (window.EVOShell && typeof window.EVOShell.split === 'function') {
            window.EVOShell.split(transcript, inputDock, {
                direction: 'vertical',
                side: 'after',
                storageKey: 'evo-code.composer.height',
                defaultSize: 112,
                min: 84,
                max: 360
            });
        }

        // ---- state ----
        let history = [];
        let chatSessionId = null;
        let unsubscribeSetup = () => {};
        let sessionPromise = null;
        let historyPromise = Promise.resolve();
        let abort = null;
        let requestId = null;
        let streaming = false;
        let pendingOrder = 0;
        let pendingQuotes = [];
        let pendingComments = [];
        let pendingAttachments = [];
        let selectionMenu = null;
        let commentEditor = null;
        const renderedMessageIds = new Set();
        // Local streaming id -> durable persisted id, for stable source references.
        const durableIds = new Map();

        // ============================================================ messages

        function clearWelcome() {
            if (welcome.parentElement) { welcome.remove(); }
        }

        function scrollToBottom() {
            transcript.scrollTop = transcript.scrollHeight;
        }

        function messageElement(id) {
            return transcript.querySelector('.chat-msg[data-message-id="'
                + cssEscape(id) + '"]');
        }

        function cssEscape(value) {
            return String(value == null ? '' : value).replace(/["\\]/g, '\\$&');
        }

        function makeMessageShell(role, messageId) {
            clearWelcome();
            const row = el('div', 'chat-msg chat-msg-' + role);
            row.dataset.role = role;
            row.dataset.messageId = messageId || uid(role === 'user' ? 'u' : 'a');
            const avatar = el('div', 'chat-avatar', role === 'user' ? 'You' : 'AI');
            const bubble = el('div', 'chat-bubble');
            const head = el('div', 'chat-msg-head');
            head.appendChild(el('span', 'chat-msg-who', role === 'user' ? 'You' : 'EVO-Code'));
            const copy = el('button', 'chat-copy');
            copy.type = 'button';
            copy.title = 'Copy message';
            const copyIcon = '<svg class="evo-icon evo-icon-sm" viewBox="0 0 24 24" '
                + 'aria-hidden="true"><rect x="9" y="9" width="11" height="11" rx="2">'
                + '</rect><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1">'
                + '</path></svg>';
            copy.innerHTML = copyIcon + '<span>Copy</span>';
            copy.onclick = () => {
                const content = bubble.querySelector('.chat-bubble-body');
                const text = row.dataset.content
                    || (content ? content.innerText : '');
                EvoCodeMarkdown.copyToClipboard(text)
                    .then(() => {
                        copy.innerHTML = copyIcon + '<span>Copied</span>';
                        setTimeout(() => {
                            copy.innerHTML = copyIcon + '<span>Copy</span>';
                        }, 1400);
                    })
                    .catch(() => {});
            };
            head.appendChild(copy);
            bubble.appendChild(head);
            const body = el('div', 'chat-bubble-body');
            bubble.appendChild(body);
            row.appendChild(avatar);
            row.appendChild(bubble);
            transcript.appendChild(row);
            return body;
        }

        function appendAssistantMessage(text, messageId) {
            const body = makeMessageShell('assistant', messageId);
            const row = body.closest('.chat-msg');
            row.dataset.content = text || '';
            body.innerHTML = EvoCodeMarkdown.renderMarkdown(text || '');
            scrollToBottom();
            return body;
        }

        /** Renders one user turn, preserving its structured context visibly. */
        function appendUserMessage(structured, messageId) {
            const body = makeMessageShell('user', messageId);
            const row = body.closest('.chat-msg');
            row.dataset.content = structuredHistoryText(structured);
            if (structured.text) {
                const main = el('div', 'chat-user-text', structured.text);
                body.appendChild(main);
            }
            if (structured.quotes && structured.quotes.length) {
                body.appendChild(contextBlock('Quoted', structured.quotes.map((quote) =>
                    renderQuoteCard(quote))));
            }
            if (structured.comments && structured.comments.length) {
                body.appendChild(contextBlock('Comments', structured.comments.map((comment) =>
                    renderCommentCard(comment))));
            }
            if (structured.attachments && structured.attachments.length) {
                body.appendChild(contextBlock('Attachments', structured.attachments.map(
                    (attachment) => renderAttachmentCard(attachment))));
            }
            scrollToBottom();
            return body;
        }

        function contextBlock(label, cards) {
            const wrap = el('div', 'chat-context-block');
            wrap.appendChild(el('div', 'chat-context-block-label', label));
            cards.forEach((card) => wrap.appendChild(card));
            return wrap;
        }

        function renderQuoteCard(quote) {
            const card = el('div', 'chat-quote');
            const head = el('div', 'chat-quote-head');
            head.appendChild(el('span', 'chat-quote-tag', 'QUOTE'));
            if (quote.sourceMessageId) {
                const link = el('button', 'chat-source-link',
                    'message ' + truncate(quote.sourceMessageId, 14));
                link.type = 'button';
                link.title = 'Jump to source message';
                link.onclick = () => focusMessage(quote.sourceMessageId);
                head.appendChild(link);
            }
            card.appendChild(head);
            card.appendChild(el('div', 'chat-quote-text', quote.text));
            return card;
        }

        function renderCommentCard(comment) {
            const card = el('div', 'chat-comment');
            const head = el('div', 'chat-comment-head');
            head.appendChild(el('span', 'chat-comment-tag', 'COMMENT'));
            if (comment.sourceMessageId) {
                const link = el('button', 'chat-source-link',
                    'message ' + truncate(comment.sourceMessageId, 14));
                link.type = 'button';
                link.onclick = () => focusMessage(comment.sourceMessageId);
                head.appendChild(link);
            }
            card.appendChild(head);
            if (comment.selectedText) {
                card.appendChild(el('div', 'chat-comment-selected', comment.selectedText));
            }
            card.appendChild(el('div', 'chat-comment-text', comment.text));
            return card;
        }

        function renderAttachmentCard(attachment) {
            const card = el('div', 'chat-attachment');
            const attachIcon = el('span', 'chat-attachment-icon');
            attachIcon.innerHTML = isImage(attachment.mimeType)
                ? '<svg class="evo-icon evo-icon-sm" viewBox="0 0 24 24" aria-hidden="true">'
                    + '<rect x="3" y="4" width="18" height="16" rx="2"></rect>'
                    + '<circle cx="8.5" cy="9.5" r="1.5"></circle>'
                    + '<path d="M21 15l-5-5L5 20"></path></svg>'
                : '<svg class="evo-icon evo-icon-sm" viewBox="0 0 24 24" aria-hidden="true">'
                    + '<path d="M21.4 11.1l-8.5 8.5a5.5 5.5 0 0 1-7.8-7.8l8.5-8.5'
                    + 'a3.7 3.7 0 0 1 5.2 5.2l-8.5 8.5a1.8 1.8 0 0 1-2.6-2.6l7.8-7.8">'
                    + '</path></svg>';
            card.appendChild(attachIcon);
            const meta = el('div', 'chat-attachment-meta');
            meta.appendChild(el('div', 'chat-attachment-name', attachment.filename || 'file'));
            meta.appendChild(el('div', 'chat-attachment-sub',
                (attachment.mimeType || 'file') + ' · '
                + formatBytes(attachment.sizeBytes || 0)
                + (attachment.hasText ? ' · text extracted' : ' · binary')));
            card.appendChild(meta);
            return card;
        }

        function focusMessage(messageId) {
            const target = messageElement(messageId);
            if (!target) { return; }
            target.scrollIntoView({ behavior: 'smooth', block: 'center' });
            target.classList.add('chat-msg-flash');
            setTimeout(() => target.classList.remove('chat-msg-flash'), 1200);
        }

        // ============================================================ selection menu

        function hideSelectionMenu() {
            if (selectionMenu && selectionMenu.parentElement) {
                selectionMenu.remove();
            }
            selectionMenu = null;
        }

        function hideCommentEditor() {
            if (commentEditor && commentEditor.parentElement) {
                commentEditor.remove();
            }
            commentEditor = null;
        }

        function captureSelection() {
            const selection = window.getSelection();
            if (!selection || selection.isCollapsed) { return null; }
            const text = selection.toString();
            if (!text || !text.trim()) { return null; }
            const range = selection.getRangeAt(0);
            const body = closestElement(range.startContainer, '.chat-bubble-body');
            const endBody = closestElement(range.endContainer, '.chat-bubble-body');
            if (!body || body !== endBody) {
                return null; // selections spanning unrelated UI are rejected
            }
            const message = body.closest('.chat-msg');
            if (!message) { return null; }
            const raw = message.dataset.content || body.innerText || '';
            const trimmed = text.trim();
            let start = raw.indexOf(trimmed);
            let end = start >= 0 ? start + trimmed.length : -1;
            if (start < 0) {
                start = -1;
                end = -1;
            }
            return {
                text: text,
                sourceType: message.dataset.role || 'message',
                sourceMessageId: message.dataset.messageId || '',
                startOffset: start,
                endOffset: end,
                contextBefore: start >= 0 ? raw.slice(Math.max(0, start - 80), start) : '',
                contextAfter: end >= 0 ? raw.slice(end, Math.min(raw.length, end + 80)) : '',
                rect: range.getBoundingClientRect()
            };
        }

        function closestElement(node, selector) {
            let current = node && node.nodeType === 3 ? node.parentElement : node;
            while (current && current.closest) {
                if (current.closest(selector) === current) {
                    return current;
                }
                current = current.parentElement;
            }
            return null;
        }

        function showSelectionMenu(payload) {
            hideSelectionMenu();
            const menu = el('div', 'chat-selection-menu');
            const quote = el('button', 'chat-selection-action', 'Quote');
            quote.type = 'button';
            quote.onclick = () => {
                addQuote(payload);
                hideSelectionMenu();
                clearBrowserSelection();
            };
            const comment = el('button', 'chat-selection-action', 'Comment');
            comment.type = 'button';
            comment.onclick = () => {
                hideSelectionMenu();
                openCommentEditor(payload);
            };
            menu.appendChild(quote);
            menu.appendChild(comment);
            document.body.appendChild(menu);
            positionFloating(menu, payload.rect);
            selectionMenu = menu;
        }

        function positionFloating(node, rect) {
            const margin = 8;
            const width = node.offsetWidth || 180;
            let left = rect.left + rect.width / 2 - width / 2;
            left = Math.max(margin, Math.min(left, window.innerWidth - width - margin));
            let top = rect.bottom + 6;
            if (top + (node.offsetHeight || 40) > window.innerHeight - margin) {
                top = Math.max(margin, rect.top - (node.offsetHeight || 40) - 6);
            }
            node.style.position = 'fixed';
            node.style.left = left + 'px';
            node.style.top = top + 'px';
            node.style.zIndex = '10000';
        }

        function openCommentEditor(payload) {
            hideCommentEditor();
            const box = el('div', 'chat-comment-editor');
            const label = el('div', 'chat-comment-editor-label', 'Comment on');
            const selected = el('div', 'chat-comment-editor-selected', payload.text);
            const input = el('textarea', 'chat-comment-editor-input');
            input.rows = 3;
            input.placeholder = 'e.g. This statement is incorrect; explain this section…';
            const buttons = el('div', 'chat-comment-editor-buttons');
            const cancel = el('button', 'btn btn-small', 'Cancel');
            cancel.type = 'button';
            cancel.onclick = () => {
                hideCommentEditor();
                clearBrowserSelection();
            };
            const add = el('button', 'btn btn-primary btn-small', 'Add comment');
            add.type = 'button';
            const commit = () => {
                const text = input.value.trim();
                if (!text) {
                    input.classList.add('chat-input-error');
                    input.focus();
                    return;
                }
                addComment(payload, text);
                hideCommentEditor();
                clearBrowserSelection();
            };
            add.onclick = commit;
            input.onkeydown = (event) => {
                if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) {
                    event.preventDefault();
                    commit();
                } else if (event.key === 'Escape') {
                    hideCommentEditor();
                    clearBrowserSelection();
                }
            };
            buttons.appendChild(cancel);
            buttons.appendChild(add);
            box.appendChild(label);
            box.appendChild(selected);
            box.appendChild(input);
            box.appendChild(buttons);
            document.body.appendChild(box);
            positionFloating(box, payload.rect);
            commentEditor = box;
            setTimeout(() => input.focus(), 10);
        }

        function clearBrowserSelection() {
            const selection = window.getSelection();
            if (selection) { selection.removeAllRanges(); }
        }

        transcript.addEventListener('mouseup', () => {
            setTimeout(() => {
                const payload = captureSelection();
                if (payload) { showSelectionMenu(payload); }
                else { hideSelectionMenu(); }
            }, 0);
        });
        transcript.addEventListener('keyup', (event) => {
            if (event.shiftKey || event.key === 'Shift') {
                const payload = captureSelection();
                if (payload) { showSelectionMenu(payload); }
            }
        });
        transcript.addEventListener('scroll', hideSelectionMenu);
        const onDocumentMouseDown = (event) => {
            if (selectionMenu && !selectionMenu.contains(event.target)) {
                hideSelectionMenu();
            }
            if (commentEditor && !commentEditor.contains(event.target)) {
                hideCommentEditor();
            }
        };
        const onDocumentKeyDown = (event) => {
            if (event.key === 'Escape') {
                hideSelectionMenu();
                hideCommentEditor();
            }
        };
        document.addEventListener('mousedown', onDocumentMouseDown, true);
        document.addEventListener('keydown', onDocumentKeyDown);

        // ============================================================ pending context

        function addQuote(payload) {
            pendingQuotes.push({
                id: uid('q'),
                text: payload.text,
                sourceType: payload.sourceType,
                sourceMessageId: payload.sourceMessageId,
                startOffset: payload.startOffset,
                endOffset: payload.endOffset,
                contextBefore: payload.contextBefore,
                contextAfter: payload.contextAfter,
                order: pendingOrder++
            });
            renderPendingContext();
            composer.focus();
        }

        function addComment(payload, text) {
            pendingComments.push({
                id: uid('c'),
                text: text,
                quoteId: '',
                sourceMessageId: payload.sourceMessageId,
                selectedText: payload.text,
                order: pendingOrder++
            });
            renderPendingContext();
            composer.focus();
        }

        function removePending(kind, id) {
            if (kind === 'quote') {
                pendingQuotes = pendingQuotes.filter((item) => item.id !== id);
            } else if (kind === 'comment') {
                pendingComments = pendingComments.filter((item) => item.id !== id);
            } else if (kind === 'attachment') {
                pendingAttachments = pendingAttachments.filter((item) => item.id !== id);
            }
            renderPendingContext();
        }

        function clearPending() {
            pendingQuotes = [];
            pendingComments = [];
            pendingAttachments = [];
            pendingOrder = 0;
            renderPendingContext();
        }

        function renderPendingContext() {
            contextList.innerHTML = '';
            const total = pendingQuotes.length + pendingComments.length
                + pendingAttachments.length;
            contextArea.hidden = total === 0;
            contextCount.textContent = total ? String(total) : '';
            if (!total) { return; }

            pendingQuotes.forEach((quote) => {
                contextList.appendChild(pendingCard('QUOTE', 'quote', quote.id,
                    () => truncate(quote.text, 220),
                    () => 'from ' + (quote.sourceType || 'message')
                        + (quote.sourceMessageId
                            ? ' ' + truncate(quote.sourceMessageId, 12) : ''),
                    null));
            });
            pendingComments.forEach((comment) => {
                pendingCard('COMMENT', 'comment', comment.id,
                    () => comment.text,
                    () => (comment.selectedText
                        ? 'on: "' + truncate(comment.selectedText, 90) + '"' : 'general comment'),
                    (card) => startCommentEdit(comment, card));
            });
            pendingAttachments.forEach((attachment) => {
                const card = el('div', 'chat-context-card chat-context-attachment');
                const head = el('div', 'chat-context-card-head');
                head.appendChild(el('span', 'chat-context-type', 'FILE'));
                head.appendChild(el('span', 'chat-context-name',
                    attachment.filename || 'file'));
                const remove = el('button', 'chat-context-remove', '✕');
                remove.type = 'button';
                remove.title = 'Remove attachment';
                remove.onclick = () => removePending('attachment', attachment.id);
                head.appendChild(remove);
                card.appendChild(head);
                const meta = el('div', 'chat-context-meta');
                meta.textContent = attachment.status === 'error'
                    ? (attachment.error || 'upload failed')
                    : (attachment.mimeType || 'file') + ' · '
                        + formatBytes(attachment.sizeBytes || 0);
                card.appendChild(meta);
                if (attachment.status === 'uploading') {
                    card.classList.add('chat-context-busy');
                }
                if (attachment.status === 'error') {
                    const retry = el('button', 'btn btn-small', 'Retry');
                    retry.type = 'button';
                    retry.onclick = () => uploadAttachment(attachment.file, attachment);
                    card.appendChild(retry);
                }
                if (attachment.previewUrl) {
                    const image = el('img', 'chat-attachment-thumb');
                    image.src = attachment.previewUrl;
                    image.alt = attachment.filename || 'attachment preview';
                    card.appendChild(image);
                }
                contextList.appendChild(card);
            });
        }

        function pendingCard(type, kind, id, bodyText, metaText, onEdit) {
            const card = el('div', 'chat-context-card');
            const head = el('div', 'chat-context-card-head');
            head.appendChild(el('span', 'chat-context-type', type));
            const meta = el('span', 'chat-context-meta', metaText());
            head.appendChild(meta);
            const remove = el('button', 'chat-context-remove', '✕');
            remove.type = 'button';
            remove.title = 'Remove';
            remove.onclick = () => removePending(kind, id);
            head.appendChild(remove);
            card.appendChild(head);
            const body = el('div', 'chat-context-body', bodyText());
            card.appendChild(body);
            if (onEdit) {
                const edit = el('button', 'chat-context-edit', 'Edit');
                edit.type = 'button';
                edit.onclick = () => onEdit(card);
                card.appendChild(edit);
            }
            contextList.appendChild(card);
            return card;
        }

        function startCommentEdit(comment, card) {
            const body = card.querySelector('.chat-context-body');
            const input = el('textarea', 'chat-comment-editor-input');
            input.rows = 3;
            input.value = comment.text;
            const buttons = el('div', 'chat-comment-editor-buttons');
            const cancel = el('button', 'btn btn-small', 'Cancel');
            cancel.type = 'button';
            cancel.onclick = renderPendingContext;
            const save = el('button', 'btn btn-primary btn-small', 'Save');
            save.type = 'button';
            save.onclick = () => {
                const value = input.value.trim();
                if (!value) {
                    input.classList.add('chat-input-error');
                    return;
                }
                comment.text = value;
                renderPendingContext();
            };
            buttons.appendChild(cancel);
            buttons.appendChild(save);
            body.innerHTML = '';
            body.appendChild(input);
            body.appendChild(buttons);
            input.focus();
        }

        contextClear.onclick = clearPending;

        // ============================================================ attachments

        attachBtn.onclick = () => fileInput.click();
        fileInput.onchange = () => {
            const files = Array.from(fileInput.files || []);
            fileInput.value = '';
            files.forEach((file) => addFiles([file]));
        };

        function addFiles(files) {
            (files || []).forEach((incoming) => {
                const file = namedFile(incoming);
                const extension = extensionOf(file.name);
                if (!isSupportedFile(file, extension)) {
                    EvoCodeApp.logConsole('error', 'Unsupported file type "'
                        + (extension || file.type || 'unknown') + '" for ' + file.name
                        + '. Supported: source/config/text files, images and PDFs.');
                    showTransientProblem('Unsupported file type',
                        file.name + ' (.' + (extension || '?') + ') is not supported. '
                        + 'Attach source, config, text, image or PDF files.');
                    return;
                }
                if (file.size > MAX_ATTACHMENT_BYTES) {
                    EvoCodeApp.logConsole('error', 'Attachment ' + file.name
                        + ' exceeds the 10 MiB limit.');
                    showTransientProblem('File too large',
                        file.name + ' is ' + formatBytes(file.size)
                        + '; the limit is 10 MB.');
                    return;
                }
                if (file.size === 0) {
                    showTransientProblem('Empty file', file.name + ' is empty.');
                    return;
                }
                const entry = {
                    id: uid('att'),
                    filename: file.name,
                    mimeType: file.type || '',
                    sizeBytes: file.size,
                    status: 'uploading',
                    file: file,
                    previewUrl: isImage(file.type) ? URL.createObjectURL(file) : null
                };
                pendingAttachments.push(entry);
                renderPendingContext();
                uploadAttachment(file, entry);
            });
        }

        /**
         * Gives clipboard/drag payloads a usable filename. Pasted screenshots are often
         * exposed as a nameless Blob (or "blob"/"image") with only a MIME type; without a
         * name the server-side type/extension validation would reject them.
         */
        function namedFile(file) {
            if (!file) { return file; }
            const original = String(file.name || '').trim();
            const hasExtension = extensionOf(original) !== '';
            if (hasExtension) { return file; }
            const mime = String(file.type || '').toLowerCase();
            const extension = mimeExtension(mime);
            const base = original && original !== 'blob' && original !== 'image'
                ? original : 'pasted-' + Date.now();
            const name = base + (extension ? '.' + extension : '');
            try {
                return new File([file], name, {
                    type: file.type || 'application/octet-stream',
                    lastModified: file.lastModified || Date.now()
                });
            } catch (e) {
                return file; // File constructor unavailable: keep the original blob
            }
        }

        function mimeExtension(mime) {
            if (mime === 'image/png') { return 'png'; }
            if (mime === 'image/jpeg' || mime === 'image/jpg') { return 'jpg'; }
            if (mime === 'image/gif') { return 'gif'; }
            if (mime === 'image/webp') { return 'webp'; }
            if (mime === 'image/bmp') { return 'bmp'; }
            if (mime === 'image/svg+xml') { return 'svg'; }
            if (mime === 'application/pdf') { return 'pdf'; }
            if (mime === 'application/json') { return 'json'; }
            if (mime === 'application/xml' || mime === 'text/xml') { return 'xml'; }
            if (mime === 'application/yaml' || mime === 'text/yaml') { return 'yaml'; }
            if (mime.startsWith('text/')) { return 'txt'; }
            return '';
        }

        /**
         * The extension whitelist is the primary check, but pasted screenshots and some
         * dropped files have no extension. Accept them when the MIME type is a supported
         * text/config/image/document type.
         */
        function isSupportedFile(file, extension) {
            if (SUPPORTED_EXTENSIONS.has(extension)) { return true; }
            const mime = String(file.type || '').toLowerCase();
            if (!mime || mime === 'application/octet-stream') { return false; }
            return mime.startsWith('image/')
                || mime.startsWith('text/')
                || mime === 'application/pdf'
                || mime.includes('json')
                || mime.includes('xml')
                || mime.includes('yaml');
        }

        /**
         * Collects every file in a DataTransfer/Clipboard payload. Browsers expose pasted
         * screenshots through `items` (kind=file) even when `files` is empty, so both are
         * read and de-duplicated.
         */
        function collectFiles(dataTransfer) {
            const files = [];
            if (!dataTransfer) { return files; }
            const seen = new Set();
            const add = (file) => {
                if (!file) { return; }
                const key = [file.name, file.size, file.type].join('|');
                if (seen.has(key)) { return; }
                seen.add(key);
                files.push(file);
            };
            if (dataTransfer.files) {
                Array.from(dataTransfer.files).forEach(add);
            }
            if (dataTransfer.items) {
                for (const item of Array.from(dataTransfer.items)) {
                    if (item.kind === 'file' && typeof item.getAsFile === 'function') {
                        add(item.getAsFile());
                    }
                }
            }
            return files;
        }

        function hasFiles(dataTransfer) {
            if (!dataTransfer) { return false; }
            if (dataTransfer.files && dataTransfer.files.length) { return true; }
            if (dataTransfer.items) {
                for (const item of Array.from(dataTransfer.items)) {
                    if (item.kind === 'file') { return true; }
                }
            }
            return Array.from(dataTransfer.types || []).includes('Files');
        }

        async function uploadAttachment(file, entry) {
            entry.status = 'uploading';
            entry.error = '';
            renderPendingContext();
            try {
                const contentBase64 = await readBase64(file);
                const sessionId = chatSessionId || await ensureChatSession();
                const stored = await EvoCodeApi.post('/api/v1/attachments', {
                    sessionId: sessionId || undefined,
                    filename: file.name,
                    mimeType: file.type || 'application/octet-stream',
                    contentBase64: contentBase64
                });
                entry.id = stored.id;
                entry.filename = stored.filename || file.name;
                entry.mimeType = stored.mimeType || file.type || '';
                entry.sizeBytes = stored.sizeBytes || file.size;
                entry.hasText = stored.hasText;
                entry.status = 'ready';
                EvoCodeApp.logConsole('info', 'Attached ' + entry.filename
                    + ' (' + formatBytes(entry.sizeBytes) + ')');
            } catch (e) {
                entry.status = 'error';
                entry.error = 'upload failed: ' + (e.message || e);
                EvoCodeApp.logConsole('error', 'Attachment upload failed for '
                    + file.name + ': ' + entry.error);
            }
            renderPendingContext();
        }

        function readBase64(file) {
            return new Promise((resolve, reject) => {
                const reader = new FileReader();
                reader.onerror = () => reject(new Error('cannot read file'));
                reader.onload = () => {
                    const result = String(reader.result || '');
                    const comma = result.indexOf(',');
                    resolve(comma >= 0 ? result.slice(comma + 1) : result);
                };
                reader.readAsDataURL(file);
            });
        }

        function isImage(mimeType) {
            return String(mimeType || '').startsWith('image/');
        }

        // Drag/drop and paste are accepted anywhere in the chat view (not only over the
        // composer), because users naturally drop screenshots/files onto the transcript
        // or the input area.
        let dragDepth = 0;

        function highlightDropZone(active) {
            composerWrap.classList.toggle('chat-drop-active', active);
        }

        function resetDropZone() {
            dragDepth = 0;
            highlightDropZone(false);
        }

        root.addEventListener('dragenter', (event) => {
            if (!hasFiles(event.dataTransfer)) { return; }
            event.preventDefault();
            dragDepth++;
            highlightDropZone(true);
        }, true);
        root.addEventListener('dragover', (event) => {
            if (!hasFiles(event.dataTransfer)) { return; }
            event.preventDefault();
            if (event.dataTransfer) { event.dataTransfer.dropEffect = 'copy'; }
            highlightDropZone(true);
        }, true);
        root.addEventListener('dragleave', (event) => {
            if (!hasFiles(event.dataTransfer)) { return; }
            const next = event.relatedTarget;
            if (!next || !root.contains(next)) {
                resetDropZone();
                return;
            }
            dragDepth = Math.max(0, dragDepth - 1);
            if (dragDepth === 0) { highlightDropZone(false); }
        }, true);
        root.addEventListener('dragend', resetDropZone, true);
        root.addEventListener('drop', (event) => {
            if (!hasFiles(event.dataTransfer)) { return; }
            event.preventDefault();
            event.stopPropagation();
            resetDropZone();
            addFiles(collectFiles(event.dataTransfer));
        }, true);
        root.addEventListener('paste', (event) => {
            const files = collectFiles(event.clipboardData)
                .filter((file) => file && file.size > 0);
            if (files.length) {
                event.preventDefault();
                addFiles(files);
            }
            // No files: let the browser paste ordinary text normally.
        }, true);

        // ============================================================ streaming

        function setStreaming(value) {
            streaming = value;
            sendBtn.disabled = value;
            stopBtn.disabled = !value;
            composer.disabled = value;
            attachBtn.disabled = value;
        }

        async function send() {
            if (streaming) { return; }
            const prompt = composer.value.trim();
            const readyAttachments = pendingAttachments.filter((item) =>
                item.status === 'ready');
            if (pendingAttachments.some((item) => item.status === 'uploading')) {
                EvoCodeApp.logConsole('error', 'Wait for the attachment upload to finish.');
                return;
            }
            if (!prompt && !pendingQuotes.length && !pendingComments.length
                && !readyAttachments.length) {
                return;
            }
            const selection = (window.EvoCodeApp && window.EvoCodeApp.getSelection)
                ? window.EvoCodeApp.getSelection() : { runtimeId: null, modelId: null };
            if (!selection.runtimeId || !selection.modelId) {
                EvoCodeApp.logConsole('error',
                    'Choose a runtime and model in the top bar before sending.');
                return;
            }

            const quotes = pendingQuotes.slice();
            const comments = pendingComments.slice();
            const attachments = readyAttachments.slice();
            const setupCtx = (window.EvoCodeApp
                && typeof EvoCodeApp.getWorkspaceContext === 'function')
                ? EvoCodeApp.getWorkspaceContext() : null;
            let sessionId = null;
            try {
                sessionId = await ensureChatSession();
            } catch (e) {
                EvoCodeApp.logConsole('warning', 'Chat is not persisted: '
                    + (e.message || e));
            }
            if (sessionId) {
                await historyPromise;
            }
            if (tabId && window.EvoCodeApp && typeof EvoCodeApp.setTabTitle === 'function'
                    && prompt) {
                EvoCodeApp.setTabTitle(tabId, truncate(prompt.replace(/\s+/g, ' '), 36));
            }
            const payload = {
                runtimeId: selection.runtimeId,
                model: selection.modelId,
                messages: history.slice(),
                text: prompt,
                quotes: quotes.map(quotePayload),
                comments: comments.map(commentPayload),
                attachments: attachments.map((item) => ({ id: item.id })),
                workspaceId: setupCtx && setupCtx.workspaceId
                    ? setupCtx.workspaceId : undefined,
                repositoryId: setupCtx && setupCtx.repositoryId
                    ? setupCtx.repositoryId : undefined
            };
            if (sessionId) { payload.sessionId = sessionId; }

            setStreaming(true);
            abort = new AbortController();
            requestId = null;
            let full = '';
            let accepted = false;
            let assistantBody = null;

            try {
                const response = await fetch(EvoCodeApi.base + '/api/v1/inference/chat/stream', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(payload),
                    signal: abort.signal
                });
                if (!response.ok) {
                    let message = 'HTTP ' + response.status;
                    try {
                        const error = await response.json();
                        message = (error && error.message) || message;
                    } catch (e) { /* non-json error */ }
                    throw new Error(message);
                }
                accepted = true;
                // The backend accepted the turn: clear only now, so a failed
                // submission never loses pending context.
                composer.value = '';
                clearPending();
                const userText = { text: prompt, quotes: quotes, comments: comments,
                    attachments: attachments };
                appendUserMessage(userText, uid('u'));
                if (!sessionId) {
                    history.push({ role: 'user', content: structuredHistoryText(userText) });
                }
                assistantBody = makeMessageShell('assistant');
                assistantBody.classList.add('chat-streaming');
                assistantBody.textContent = '…';

                const reader = response.body.getReader();
                const decoder = new TextDecoder();
                let buffer = '';
                let finished = false;

                const pump = () => reader.read().then(({ done, value }) => {
                    buffer += decoder.decode(value || new Uint8Array(),
                        { stream: !done });
                    let idx;
                    while ((idx = buffer.indexOf('\n\n')) >= 0) {
                        handleFrame(buffer.slice(0, idx));
                        buffer = buffer.slice(idx + 2);
                    }
                    if (!done && !finished) {
                        return pump();
                    }
                });

                const handleFrame = (frame) => {
                    let event = '';
                    let data = '';
                    for (const line of frame.split('\n')) {
                        if (line.startsWith('event:')) {
                            event = line.slice(6).trim();
                        } else if (line.startsWith('data:')) {
                            data += (data ? '\n' : '') + line.slice(5).trim();
                        }
                    }
                    if (!data) { return; }
                    let parsed;
                    try { parsed = JSON.parse(data); } catch (e) { return; }
                    if (event === 'start') {
                        requestId = parsed.requestId;
                    } else if (event === 'done') {
                        finished = true;
                        const text = parsed.content || full;
                        const row = assistantBody.closest('.chat-msg');
                        const localId = row.dataset.messageId;
                        row.dataset.content = text;
                        assistantBody.innerHTML = EvoCodeMarkdown.renderMarkdown(text);
                        assistantBody.classList.remove('chat-streaming');
                        if (parsed.messageId) {
                            // Resolve the live-stream local id to the durable message id
                            // so quotes/comments reference the persisted identity.
                            durableIds.set(localId, parsed.messageId);
                            row.dataset.messageId = parsed.messageId;
                        }
                        if (parsed.cancelled) {
                            assistantBody.appendChild(
                                el('span', 'chat-note', ' [cancelled]'));
                        } else if (!text || !text.trim()) {
                            assistantBody.appendChild(el('div', 'chat-note',
                                'The model returned no content. Choose another model or '
                                + 'runtime in the top bar.'));
                        } else if (window.EvoCodeApp && EvoCodeApp.clearModelHealth) {
                            EvoCodeApp.clearModelHealth(selection.runtimeId,
                                selection.modelId);
                        }
                        if (!sessionId) {
                            history.push({ role: 'assistant', content: text });
                        }
                        endStream();
                        scrollToBottom();
                        if (sessionId) { historyPromise = refreshHistory(sessionId); }
                    } else if (event === 'error') {
                        finished = true;
                        assistantBody.classList.remove('chat-streaming');
                        const message = parsed.message || 'failed';
                        assistantBody.appendChild(
                            el('span', 'chat-error', ' ⚠ ' + message));
                        if (window.EvoCodeApp && EvoCodeApp.recordModelFailure) {
                            EvoCodeApp.recordModelFailure(selection.runtimeId,
                                selection.modelId, message);
                        }
                        if (window.EvoCodeApp && EvoCodeApp.logConsole) {
                            EvoCodeApp.logConsole('error', 'inference ('
                                + selection.runtimeId + '/' + selection.modelId + '): '
                                + message);
                        }
                        const alternative = window.EvoCodeApp
                            && EvoCodeApp.alternativeRuntime
                            ? EvoCodeApp.alternativeRuntime(selection.runtimeId) : null;
                        if (alternative) {
                            const switchButton = el('button', 'chat-error-action',
                                'Use ' + (alternative.name || alternative.id) + ' instead');
                            switchButton.type = 'button';
                            switchButton.onclick = () => {
                                EvoCodeApp.switchRuntime(alternative.id);
                                switchButton.disabled = true;
                            };
                            assistantBody.appendChild(switchButton);
                        }
                        endStream();
                        scrollToBottom();
                        if (sessionId) { historyPromise = refreshHistory(sessionId); }
                    } else if (typeof parsed.token === 'string') {
                        full += parsed.token;
                        assistantBody.innerHTML = EvoCodeMarkdown.renderMarkdown(full);
                        scrollToBottom();
                    }
                };
                await pump();
            } catch (e) {
                if (assistantBody) {
                    assistantBody.classList.remove('chat-streaming');
                    if (e.name !== 'AbortError') {
                        assistantBody.appendChild(
                            el('span', 'chat-error', ' ⚠ ' + e.message));
                    }
                }
                if (e.name !== 'AbortError') {
                    if (window.EvoCodeApp && EvoCodeApp.recordModelFailure) {
                        EvoCodeApp.recordModelFailure(selection.runtimeId,
                            selection.modelId, e.message || 'no response');
                    }
                    if (window.EvoCodeApp && EvoCodeApp.logConsole) {
                        EvoCodeApp.logConsole('error', 'inference ('
                            + selection.runtimeId + '/' + selection.modelId + '): '
                            + e.message);
                    }
                }
                if (!accepted) {
                    // Nothing was submitted: keep the composer and all pending items.
                    EvoCodeApp.logConsole('error', 'Submission failed: ' + e.message);
                    if (window.EvoCodeApp && window.EvoCodeApp.providerProblem) {
                        window.EvoCodeApp.providerProblem(selection.runtimeId,
                            e.message || 'no response');
                    }
                }
                endStream();
                scrollToBottom();
            }
        }

        function endStream() {
            setStreaming(false);
            abort = null;
            requestId = null;
            composer.focus();
        }

        function quotePayload(quote) {
            return {
                id: quote.id,
                text: quote.text,
                sourceType: quote.sourceType,
                sourceMessageId: translateSourceId(quote.sourceMessageId),
                startOffset: quote.startOffset,
                endOffset: quote.endOffset,
                contextBefore: quote.contextBefore,
                contextAfter: quote.contextAfter,
                order: quote.order
            };
        }

        function commentPayload(comment) {
            return {
                id: comment.id,
                text: comment.text,
                quoteId: comment.quoteId || '',
                sourceMessageId: translateSourceId(comment.sourceMessageId || ''),
                selectedText: comment.selectedText || '',
                order: comment.order
            };
        }

        /** Maps a temporary streaming id to the durable persisted message id. */
        function translateSourceId(id) {
            if (id && durableIds.has(id)) {
                return durableIds.get(id);
            }
            return id || '';
        }

        // ============================================================ persistence

        async function ensureChatSession() {
            if (chatSessionId) { return chatSessionId; }
            if (sessionPromise) { return sessionPromise; }
            sessionPromise = (async () => {
                const ctx = (window.EvoCodeApp && typeof EvoCodeApp.getWorkspaceContext === 'function')
                    ? EvoCodeApp.getWorkspaceContext() : null;
                let workspaceId = ctx && ctx.workspaceId ? ctx.workspaceId : '';
                const workspaceSelect = document.getElementById('top-workspace');
                if (!workspaceId && workspaceSelect && workspaceSelect.value) {
                    workspaceId = workspaceSelect.value;
                }
                if (!workspaceId) {
                    const workspaces = await EvoCodeApi.get('/api/v1/workspaces');
                    workspaceId = workspaces && workspaces.length ? workspaces[0].id : '';
                }
                if (!workspaceId) {
                    throw new Error('no workspace available');
                }
                const selection = (window.EvoCodeApp && window.EvoCodeApp.getSelection)
                    ? window.EvoCodeApp.getSelection() : { runtimeId: null, modelId: null };
                const metadata = {};
                if (ctx && ctx.repositoryId) {
                    metadata.repositoryId = ctx.repositoryId;
                    metadata.repositoryName = ctx.repositoryName || '';
                    metadata.repositoryPath = ctx.repositoryPath || '';
                }
                if (ctx && ctx.workspaceName) {
                    metadata.workspaceName = ctx.workspaceName;
                }
                const created = await EvoCodeApi.post('/api/v1/sessions', {
                    title: 'Chat ' + new Date().toLocaleString(),
                    workspaceId: workspaceId,
                    providerId: selection.runtimeId || undefined,
                    modelId: selection.modelId || undefined,
                    metadata: Object.keys(metadata).length ? metadata : undefined
                });
                chatSessionId = created.id;
                saveChatSession(chatSessionId, workspaceId);
                renderSetup();
                return chatSessionId;
            })();
            try {
                return await sessionPromise;
            } finally {
                sessionPromise = null;
            }
        }

        async function refreshHistory(sessionId) {
            try {
                const messages = await EvoCodeApi.get('/api/v1/sessions/'
                    + sessionId + '/messages');
                history = (messages || [])
                    .filter((message) => message.role === 'USER'
                        || message.role === 'ASSISTANT')
                    .map((message) => ({
                        role: message.role === 'USER' ? 'user' : 'assistant',
                        content: message.content
                    }));
            } catch (e) {
                EvoCodeApp.logConsole('warning', 'Could not refresh chat history: '
                    + (e.message || e));
            }
        }

        async function restoreSession() {
            if (!options.restoreSession) { return; }
            const saved = readChatSession();
            if (!saved || !saved.sessionId) { return; }
            if (chatSessionId) { return; }
            chatSessionId = saved.sessionId;
            try {
                const messages = await EvoCodeApi.get('/api/v1/sessions/'
                    + saved.sessionId + '/messages');
                if (chatSessionId !== saved.sessionId) { return; }
                if (!messages || !messages.length) { return; }
                messages.forEach((message) => {
                    if (message.role === 'USER') {
                        const metadata = message.metadata;
                        if (metadata && (metadata.quotes || metadata.comments
                            || metadata.attachments || metadata.text)) {
                            appendUserMessage({
                                text: metadata.text || message.content,
                                quotes: metadata.quotes || [],
                                comments: metadata.comments || [],
                                attachments: metadata.attachments || []
                            }, message.id);
                        } else {
                            appendUserMessage({ text: message.content }, message.id);
                        }
                    } else if (message.role === 'ASSISTANT') {
                        appendAssistantMessage(message.content, message.id);
                    }
                });
                await refreshHistory(saved.sessionId);
            } catch (e) {
                clearChatSession();
                chatSessionId = null;
            }
        }

        function structuredHistoryText(structured) {
            let out = structured.text || '';
            if (structured.quotes && structured.quotes.length) {
                out += '\n\n[Quoted context]\n' + structured.quotes.map((quote) =>
                    '> ' + quote.text).join('\n');
            }
            if (structured.comments && structured.comments.length) {
                out += '\n\n[Comments]\n' + structured.comments.map((comment) =>
                    (comment.selectedText ? '"' + comment.selectedText + '": ' : '')
                    + comment.text).join('\n');
            }
            if (structured.attachments && structured.attachments.length) {
                out += '\n\n[Attachments]\n' + structured.attachments.map((attachment) =>
                    attachment.filename).join('\n');
            }
            return out;
        }

        function showTransientProblem(title, message) {
            if (window.EvoCodeApp && window.EvoCodeApp.toast) {
                window.EvoCodeApp.toast(title + ': ' + message);
                return;
            }
            EvoCodeApp.logConsole('warning', title + ': ' + message);
        }

        // ============================================================ controls

        stopBtn.onclick = () => {
            if (abort) { abort.abort(); }
            if (requestId) {
                EvoCodeApi.post('/api/v1/inference/cancel', { requestId }).catch(() => {});
            }
            setStreaming(false);
        };
        clearBtn.onclick = () => {
            if (window.EvoCodeApp && typeof EvoCodeApp.openChat === 'function') {
                EvoCodeApp.openChat();
            } else if (window.EvoCodeApp && typeof EvoCodeApp.newChat === 'function') {
                EvoCodeApp.newChat();
            }
        };
        sendBtn.onclick = send;
        composer.onkeydown = (event) => {
            if (event.key === 'Enter' && !event.shiftKey) {
                event.preventDefault();
                send();
            }
        };

        // ---- setup / runtime-model selection ----
        if (window.EvoCodeApp && typeof EvoCodeApp.onWorkspaceContext === 'function') {
            unsubscribeSetup = EvoCodeApp.onWorkspaceContext(() => renderSetup());
        } else {
            renderSetup();
        }
        renderPendingContext();
        if (options.initialSessionId) {
            chatSessionId = options.initialSessionId;
        }
        restoreSession();
        setTimeout(() => composer.focus(), 50);
        root._destroy = () => {
            try { if (abort) { abort.abort(); } } catch (e) { /* ignore */ }
            try { unsubscribeSetup(); } catch (e) { /* ignore */ }
            try {
                document.removeEventListener('mousedown', onDocumentMouseDown, true);
                document.removeEventListener('keydown', onDocumentKeyDown);
            } catch (e) { /* ignore */ }
            try { hideSelectionMenu(); hideCommentEditor(); } catch (e) { /* ignore */ }
        };
        return root;
    }

    return { render };
})();
