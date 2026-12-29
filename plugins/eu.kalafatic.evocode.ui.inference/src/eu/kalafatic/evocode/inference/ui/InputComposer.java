package eu.kalafatic.evocode.inference.ui;

import eu.kalafatic.evocode.inference.ui.model.AnchoredComment;
import eu.kalafatic.evocode.inference.ui.model.QuoteSelection;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.ScrolledComposite;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.DND;
import org.eclipse.swt.dnd.DropTarget;
import org.eclipse.swt.dnd.DropTargetAdapter;
import org.eclipse.swt.dnd.DropTargetEvent;
import org.eclipse.swt.dnd.FileTransfer;
import org.eclipse.swt.dnd.ImageTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.dnd.TransferData;
import org.eclipse.swt.events.KeyAdapter;
import org.eclipse.swt.events.KeyEvent;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.graphics.ImageLoader;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The prompt composer: a multiline input (Enter sends, Shift+Enter inserts a newline),
 * a bounded pending-context area (quotes, anchored comments, attachments), and
 * Send/Stop/Clear controls. Never blocks; all callbacks are fire-and-forget.
 *
 * <p>Adding a quote or comment never submits inference. All pending items are submitted
 * together with the next prompt in one logical turn. A snapshot of the last submission is
 * retained so a recoverable backend failure can restore it.</p>
 */
public final class InputComposer {

    /** Callbacks into the workspace composite/backend. */
    public interface Listener {
        void onSend(String text, List<String> attachmentPaths);

        void onStop();

        /** Invoked by the optional "Run task" action (defaults to onSend). */
        default void onSendTask(String text, List<String> attachmentPaths) {
            onSend(text, attachmentPaths);
        }

        /**
         * Invoked by Send with the complete structured turn. The default preserves the
         * legacy behavior for products that have not adopted structured input.
         */
        default void onSendStructured(String text, List<QuoteSelection> quotes,
                                      List<AnchoredComment> comments,
                                      List<String> attachmentPaths, boolean task) {
            String prompt = StructuredPrompt.render(text, quotes, comments);
            if (task) {
                onSendTask(prompt, attachmentPaths);
            } else {
                onSend(prompt, attachmentPaths);
            }
        }
    }

    private final Composite parent;
    private final Text input;
    private final Button sendButton;
    private final Button stopButton;
    private final Button taskButton;
    private final Button attachButton;
    private final Button clearButton;
    private final Label attachmentLabel;
    private final ScrolledComposite contextScroll;
    private final Composite contextContent;
    private final List<String> attachments = new ArrayList<>();
    private final List<QuoteSelection> quotes = new ArrayList<>();
    private final List<AnchoredComment> comments = new ArrayList<>();
    private final Listener listener;
    private long order;
    private boolean busy;
    private DropTarget dropTarget;

    private String lastText = "";
    private List<QuoteSelection> lastQuotes = List.of();
    private List<AnchoredComment> lastComments = List.of();
    private List<String> lastAttachments = List.of();

    public InputComposer(Composite parent, Listener listener) {
        this.parent = parent;
        this.listener = listener;

        GridLayout layout = new GridLayout(1, false);
        layout.marginHeight = 6;
        layout.marginWidth = 6;
        layout.verticalSpacing = 4;
        parent.setLayout(layout);

        // Bounded pending-context area (scrolls instead of growing the window).
        contextScroll = new ScrolledComposite(parent, SWT.V_SCROLL);
        contextScroll.setExpandHorizontal(true);
        contextScroll.setExpandVertical(true);
        GridData contextData = new GridData(SWT.FILL, SWT.FILL, true, false);
        contextData.heightHint = 0;
        contextData.minimumHeight = 0;
        contextScroll.setLayoutData(contextData);
        contextContent = new Composite(contextScroll, SWT.NONE);
        contextContent.setLayout(new GridLayout(1, false));
        contextScroll.setContent(contextContent);
        contextScroll.setVisible(false);

        input = new Text(parent, SWT.MULTI | SWT.WRAP | SWT.V_SCROLL | SWT.BORDER);
        GridData inputData = new GridData(SWT.FILL, SWT.FILL, true, true);
        inputData.heightHint = 72;
        inputData.minimumHeight = 40;
        input.setLayoutData(inputData);
        input.setMessage("Enter a prompt \u2014 select response text to quote or comment; "
                + "Enter sends, Shift+Enter adds a new line");
        input.addKeyListener(new org.eclipse.swt.events.KeyListener() {
            @Override
            public void keyPressed(org.eclipse.swt.events.KeyEvent event) {
                if (event.keyCode == SWT.CR && (event.stateMask & SWT.MODIFIER_MASK) == 0) {
                    event.doit = false;
                    send();
                }
            }

            @Override
            public void keyReleased(org.eclipse.swt.events.KeyEvent event) {
                // nothing
            }
        });
        installDropAndPaste();

        Composite buttons = new Composite(parent, SWT.NONE);
        GridLayout buttonsLayout = new GridLayout(7, false);
        buttonsLayout.marginHeight = 0;
        buttonsLayout.marginWidth = 0;
        buttonsLayout.horizontalSpacing = 6;
        buttons.setLayout(buttonsLayout);
        buttons.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, false));

        attachButton = new Button(buttons, SWT.PUSH);
        attachButton.setText("Attach\u2026");
        attachButton.setToolTipText("Attach local files; they are uploaded and referenced "
                + "from the structured prompt (no local paths are sent to the model)");
        attachButton.addListener(SWT.Selection, event -> chooseFiles());

        clearButton = new Button(buttons, SWT.PUSH);
        clearButton.setText("Clear");
        clearButton.setToolTipText("Clear the prompt, quotes, comments and attachments");
        clearButton.addListener(SWT.Selection, event -> clearAll());

        attachmentLabel = new Label(buttons, SWT.NONE);
        attachmentLabel.setForeground(parent.getDisplay().getSystemColor(
                SWT.COLOR_DARK_GRAY));
        GridData attachmentData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        attachmentLabel.setLayoutData(attachmentData);

        taskButton = new Button(buttons, SWT.PUSH);
        taskButton.setText("Run task");
        taskButton.setToolTipText("Run this prompt as a coding task through the selected"
                + " execution backend");
        taskButton.setLayoutData(new GridData());
        taskButton.setVisible(false);
        ((GridData) taskButton.getLayoutData()).exclude = true;
        taskButton.addListener(SWT.Selection, event -> sendTask());

        stopButton = new Button(buttons, SWT.PUSH);
        stopButton.setText("Stop");
        stopButton.setToolTipText("Stop the current generation");
        stopButton.setEnabled(false);
        stopButton.addListener(SWT.Selection, event -> {
            stopButton.setEnabled(false);
            listener.onStop();
        });

        sendButton = new Button(buttons, SWT.PUSH);
        sendButton.setText("Send");
        sendButton.setToolTipText("Send the prompt and all pending context (Enter)");
        GridData sendData = new GridData();
        sendData.widthHint = 90;
        sendButton.setLayoutData(sendData);
        sendButton.addListener(SWT.Selection, event -> send());

        renderContext();
    }

    // ------------------------------------------------------------ pending context

    /** Adds one quoted selection; never triggers inference. */
    public void addQuote(QuoteSelection quote) {
        if (quote == null || !quote.valid()) {
            return;
        }
        quotes.add(quote);
        renderContext();
        input.setFocus();
    }

    /** Adds one anchored comment; never triggers inference. */
    public void addComment(AnchoredComment comment) {
        if (comment == null || !comment.valid()) {
            return;
        }
        comments.add(comment);
        renderContext();
        input.setFocus();
    }

    /** Next ordering value for a new quote/comment (keeps submission order stable). */
    public long nextOrder() {
        return order++;
    }

    /** Remaps pending source references from temporary ids to durable message ids. */
    public void remapSourceIds(java.util.Map<String, String> mapping) {
        if (mapping == null || mapping.isEmpty() || (quotes.isEmpty() && comments.isEmpty())) {
            return;
        }
        for (int i = 0; i < quotes.size(); i++) {
            QuoteSelection quote = quotes.get(i);
            String mapped = mapping.get(quote.sourceMessageId());
            if (mapped != null) {
                quotes.set(i, new QuoteSelection(quote.id(), quote.text(),
                        quote.sourceType(), mapped, quote.startOffset(), quote.endOffset(),
                        quote.contextBefore(), quote.contextAfter(), quote.order()));
            }
        }
        for (int i = 0; i < comments.size(); i++) {
            AnchoredComment comment = comments.get(i);
            String mapped = mapping.get(comment.sourceMessageId());
            if (mapped != null) {
                comments.set(i, new AnchoredComment(comment.id(), comment.text(),
                        comment.quoteId(), mapped, comment.selectedText(), comment.order()));
            }
        }
        renderContext();
    }

    /** True when any pending contextual element is present. */
    public boolean hasPendingContext() {
        return !quotes.isEmpty() || !comments.isEmpty() || !attachments.isEmpty();
    }

    /** Clears all pending input (prompt, context, attachments). */
    public void clearAll() {
        input.setText("");
        attachments.clear();
        quotes.clear();
        comments.clear();
        renderAttachmentsSummary();
        renderContext();
        input.setFocus();
    }

    /**
     * Restores the last submitted turn after a recoverable failure. Only restores when
     * nothing new has been typed in the meantime.
     */
    public void restoreLast() {
        if (input.getText() != null && !input.getText().isBlank()) {
            return;
        }
        input.setText(lastText == null ? "" : lastText);
        quotes.clear();
        quotes.addAll(lastQuotes);
        comments.clear();
        comments.addAll(lastComments);
        attachments.clear();
        attachments.addAll(lastAttachments);
        renderAttachmentsSummary();
        renderContext();
        input.setFocus();
    }

    private void renderContext() {
        for (org.eclipse.swt.widgets.Control child : contextContent.getChildren()) {
            child.dispose();
        }
        boolean visible = !quotes.isEmpty() || !comments.isEmpty()
                || !attachments.isEmpty();
        contextScroll.setVisible(visible);
        GridData data = (GridData) contextScroll.getLayoutData();
        if (!visible) {
            data.heightHint = 0;
            data.minimumHeight = 0;
            contextContent.layout(true);
            return;
        }
        int rows = quotes.size() + comments.size() + attachments.size();
        data.heightHint = Math.min(150, Math.max(30, rows * 28));
        data.minimumHeight = 30;

        buildContextRows();
        contextContent.layout(true, true);
        contextScroll.setMinSize(contextContent.computeSize(SWT.DEFAULT, SWT.DEFAULT));
    }

    private void buildContextRows() {
        for (QuoteSelection quote : List.copyOf(quotes)) {
            Composite row = contextRow();
            Label tag = new Label(row, SWT.NONE);
            tag.setText("QUOTE");
            tag.setForeground(parent.getDisplay().getSystemColor(SWT.COLOR_DARK_BLUE));
            Label text = new Label(row, SWT.WRAP);
            text.setText(shorten(quote.text(), 160));
            text.setToolTipText(quote.text());
            GridData textData = new GridData(SWT.FILL, SWT.CENTER, true, false);
            text.setLayoutData(textData);
            Button remove = new Button(row, SWT.PUSH);
            remove.setText("\u2715");
            remove.setToolTipText("Remove this quote");
            remove.addListener(SWT.Selection, event -> {
                quotes.remove(quote);
                renderContext();
            });
        }
        for (AnchoredComment comment : List.copyOf(comments)) {
            Composite row = contextRow();
            Label tag = new Label(row, SWT.NONE);
            tag.setText("COMMENT");
            tag.setForeground(parent.getDisplay().getSystemColor(SWT.COLOR_DARK_GREEN));
            Label text = new Label(row, SWT.WRAP);
            text.setText(shorten(comment.text(), 120));
            text.setToolTipText(comment.selectedText().isBlank() ? comment.text()
                    : "On: " + comment.selectedText() + "\n\n" + comment.text());
            text.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
            Button edit = new Button(row, SWT.PUSH);
            edit.setText("Edit");
            edit.addListener(SWT.Selection, event -> editComment(comment, row));
            Button remove = new Button(row, SWT.PUSH);
            remove.setText("\u2715");
            remove.setToolTipText("Remove this comment");
            remove.addListener(SWT.Selection, event -> {
                comments.remove(comment);
                renderContext();
            });
        }
        for (String path : List.copyOf(attachments)) {
            Composite row = contextRow();
            Label tag = new Label(row, SWT.NONE);
            tag.setText("FILE");
            tag.setForeground(parent.getDisplay().getSystemColor(SWT.COLOR_DARK_GRAY));
            Label text = new Label(row, SWT.WRAP);
            java.nio.file.Path file = java.nio.file.Path.of(path);
            long size = -1;
            try {
                size = java.nio.file.Files.size(file);
            } catch (Exception ignored) {
                // size is informational only
            }
            text.setText(file.getFileName() + (size >= 0 ? " (" + readableSize(size) + ")" : ""));
            text.setToolTipText(path);
            text.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
            Button remove = new Button(row, SWT.PUSH);
            remove.setText("\u2715");
            remove.setToolTipText("Remove this attachment");
            remove.addListener(SWT.Selection, event -> {
                attachments.remove(path);
                renderAttachmentsSummary();
                renderContext();
            });
        }
    }

    private Composite contextRow() {
        Composite row = new Composite(contextContent, SWT.NONE);
        GridLayout layout = new GridLayout(4, false);
        layout.marginHeight = 0;
        layout.marginWidth = 0;
        layout.verticalSpacing = 0;
        layout.horizontalSpacing = 6;
        row.setLayout(layout);
        row.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, false));
        return row;
    }

    private void editComment(AnchoredComment comment, Composite row) {
        for (org.eclipse.swt.widgets.Control child : row.getChildren()) {
            child.dispose();
        }
        row.setLayout(new GridLayout(3, false));
        Text field = new Text(row, SWT.BORDER);
        field.setText(comment.text());
        field.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        Button save = new Button(row, SWT.PUSH);
        save.setText("Save");
        save.addListener(SWT.Selection, event -> {
            String value = field.getText().strip();
            if (value.isEmpty()) {
                field.setFocus();
                return;
            }
            int index = comments.indexOf(comment);
            if (index >= 0) {
                comments.set(index, new AnchoredComment(comment.id(), value,
                        comment.quoteId(), comment.sourceMessageId(),
                        comment.selectedText(), comment.order()));
            }
            renderContext();
        });
        Button cancel = new Button(row, SWT.PUSH);
        cancel.setText("Cancel");
        cancel.addListener(SWT.Selection, event -> renderContext());
        row.layout(true, true);
        field.setFocus();
    }

    private void renderAttachmentsSummary() {
        if (attachments.isEmpty()) {
            attachmentLabel.setText("");
            return;
        }
        StringBuilder names = new StringBuilder();
        for (String path : attachments) {
            if (names.length() > 0) {
                names.append("   ");
            }
            names.append("\uD83D\uDCCE ").append(
                    java.nio.file.Path.of(path).getFileName());
        }
        attachmentLabel.setText(names.toString());
        attachmentLabel.setToolTipText(String.join("\n", attachments));
    }

    private static String shorten(String text, int max) {
        String singleLine = text == null ? "" : text.replace('\n', ' ');
        return singleLine.length() <= max ? singleLine
                : singleLine.substring(0, max) + "\u2026";
    }

    private static String readableSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(java.util.Locale.ROOT, "%.1f MB",
                bytes / (1024.0 * 1024.0));
    }

    // ------------------------------------------------------------ submission

    private void send() {
        sendInternal(false);
    }

    private void sendTask() {
        sendInternal(true);
    }

    private void sendInternal(boolean task) {
        String text = input.getText().strip();
        if (text.isEmpty() && quotes.isEmpty() && comments.isEmpty()
                && attachments.isEmpty()) {
            input.setFocus();
            return;
        }
        if (busy) {
            return;
        }
        List<String> paths = List.copyOf(attachments);
        List<QuoteSelection> quoteSnapshot = List.copyOf(quotes);
        List<AnchoredComment> commentSnapshot = List.copyOf(comments);
        lastText = text;
        lastQuotes = quoteSnapshot;
        lastComments = commentSnapshot;
        lastAttachments = paths;

        input.setText("");
        attachments.clear();
        quotes.clear();
        comments.clear();
        renderAttachmentsSummary();
        renderContext();
        listener.onSendStructured(text, quoteSnapshot, commentSnapshot, paths, task);
    }

    /**
     * Native SWT drag/drop and image/file clipboard paste. Multiple files and pasted
     * screenshots are accepted; ordinary text paste is untouched.
     */
    private void installDropAndPaste() {
        dropTarget = new DropTarget(input, DND.DROP_COPY | DND.DROP_DEFAULT);
        dropTarget.setTransfer(new Transfer[]{FileTransfer.getInstance(),
                ImageTransfer.getInstance()});
        dropTarget.addDropListener(new DropTargetAdapter() {
            @Override
            public void dragEnter(DropTargetEvent event) {
                if (FileTransfer.getInstance().isSupportedType(event.currentDataType)
                        || ImageTransfer.getInstance().isSupportedType(
                                event.currentDataType)) {
                    event.detail = DND.DROP_COPY;
                }
            }

            @Override
            public void dragOperationChanged(DropTargetEvent event) {
                if (FileTransfer.getInstance().isSupportedType(event.currentDataType)
                        || ImageTransfer.getInstance().isSupportedType(
                                event.currentDataType)) {
                    event.detail = DND.DROP_COPY;
                }
            }

            @Override
            public void drop(DropTargetEvent event) {
                if (FileTransfer.getInstance().isSupportedType(event.currentDataType)) {
                    if (event.data instanceof String[] files) {
                        for (String file : files) {
                            addAttachment(file);
                        }
                    }
                    return;
                }
                if (ImageTransfer.getInstance().isSupportedType(event.currentDataType)) {
                    if (event.data instanceof Image image) {
                        addImage(image);
                    }
                }
            }
        });

        input.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent event) {
                boolean paste = (event.stateMask & SWT.CTRL) != 0
                        && (event.keyCode == 'v' || event.keyCode == 'V');
                if (paste && pasteFromClipboard()) {
                    event.doit = false;
                }
            }
        });
    }

    /** Returns true when clipboard content was consumed as files/images. */
    private boolean pasteFromClipboard() {
        Clipboard clipboard = new Clipboard(parent.getDisplay());
        try {
            for (TransferData data : clipboard.getAvailableTypes()) {
                if (ImageTransfer.getInstance().isSupportedType(data)) {
                    Object content = clipboard.getContents(ImageTransfer.getInstance());
                    if (content instanceof Image image) {
                        addImage(image);
                        return true;
                    }
                }
                if (FileTransfer.getInstance().isSupportedType(data)) {
                    Object content = clipboard.getContents(FileTransfer.getInstance());
                    if (content instanceof String[] files && files.length > 0) {
                        for (String file : files) {
                            addAttachment(file);
                        }
                        return true;
                    }
                }
            }
        } finally {
            clipboard.dispose();
        }
        return false;
    }

    private void addAttachment(String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        Path file;
        try {
            file = Path.of(path);
            if (!Files.isRegularFile(file)) {
                return;
            }
        } catch (RuntimeException e) {
            return;
        }
        String normalized = file.toAbsolutePath().toString();
        if (!attachments.contains(normalized)) {
            attachments.add(normalized);
        }
        renderAttachmentsSummary();
        renderContext();
    }

    /** Persists a pasted/dropped SWT image as a PNG attachment. */
    private void addImage(Image image) {
        try {
            ImageLoader loader = new ImageLoader();
            loader.data = new ImageData[]{image.getImageData()};
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            loader.save(out, SWT.IMAGE_PNG);
            Path file = Files.createTempFile("evo-code-paste-", ".png");
            Files.write(file, out.toByteArray());
            addAttachment(file.toString());
        } catch (RuntimeException | java.io.IOException e) {
            // Unreadable clipboard/drop image: leave the composer unchanged.
        } finally {
            image.dispose();
        }
    }

    private void chooseFiles() {
        FileDialog dialog = new FileDialog(parent.getShell(), SWT.OPEN | SWT.MULTI);
        dialog.setText("Attach files to the prompt");
        String result = dialog.open();
        if (result == null) {
            return;
        }
        String filter = dialog.getFilterPath();
        String[] names = dialog.getFileNames();
        for (String name : names) {
            String path = filter.endsWith(java.io.File.separator)
                    ? filter + name : filter + java.io.File.separator + name;
            if (!attachments.contains(path)) {
                attachments.add(path);
            }
        }
        renderAttachmentsSummary();
        renderContext();
    }

    /** Switches between Send and Stop depending on generation state. */
    public void setBusy(boolean busy) {
        this.busy = busy;
        sendButton.setEnabled(!busy);
        stopButton.setEnabled(busy);
        attachButton.setEnabled(!busy);
        clearButton.setEnabled(!busy);
    }

    /** Displays attachment names reported by the backend. */
    public void showAttachments(List<String> names) {
        if (names == null || names.isEmpty()) {
            attachmentLabel.setText("");
            return;
        }
        attachmentLabel.setText(String.join("   ", names));
    }

    /** Shows or hides the "Run task" action. */
    public void setTaskButtonVisible(boolean visible) {
        if (taskButton.getVisible() == visible) {
            return;
        }
        taskButton.setVisible(visible);
        ((GridData) taskButton.getLayoutData()).exclude = !visible;
        taskButton.getParent().layout(true, true);
    }

    public boolean isBusy() {
        return busy;
    }

    /** Disposes native DND resources held by the composer. */
    public void dispose() {
        if (dropTarget != null) {
            try {
                dropTarget.dispose();
            } catch (RuntimeException ignored) {
                // already disposed with the control
            }
            dropTarget = null;
        }
    }

    public void setFocus() {
        input.setFocus();
    }
}
