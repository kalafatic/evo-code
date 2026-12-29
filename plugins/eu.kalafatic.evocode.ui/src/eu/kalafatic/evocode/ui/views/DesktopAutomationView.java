package eu.kalafatic.evocode.ui.views;

import com.fasterxml.jackson.databind.JsonNode;
import eu.kalafatic.evocode.ui.RuntimeConnection;
import eu.kalafatic.evocode.ui.Ui;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Group;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.ui.part.ViewPart;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * WYSIWYG Desktop Automation view integrated into the existing EVO-Code RCP workbench.
 * It consumes the same read-only HTTP endpoints backed by the shared
 * {@code DesktopAutomationService} used by the agent tools: active desktop/capabilities,
 * windows, active window, screenshot preview, bounded accessibility tree and the last
 * action/strategy/verification/error. It never executes desktop actions itself; all
 * actions stay in the existing ToolEngine/agent pipeline.
 */
public final class DesktopAutomationView extends ViewPart implements Ui.Refreshable {

    private Composite root;
    private Label capabilitiesLabel;
    private Label displaysLabel;
    private Label activeWindowLabel;
    private Label lastActionLabel;
    private Label verificationLabel;
    private Label errorLabel;
    private Table windowTable;
    private Label screenshotLabel;
    private Label screenshotInfo;
    private StyledText treeText;
    private Image screenshotImage;
    private String selectedWindowId = "";
    private String lastStatusJson = "";

    @Override
    public void createPartControl(Composite parent) {
        root = new Composite(parent, SWT.NONE);
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 5;
        layout.marginHeight = 5;
        layout.verticalSpacing = 5;
        root.setLayout(layout);

        Composite toolbar = new Composite(root, SWT.NONE);
        toolbar.setLayout(new GridLayout(4, false));
        toolbar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        Button refresh = new Button(toolbar, SWT.PUSH);
        refresh.setText("Refresh status & windows");
        refresh.addListener(SWT.Selection, e -> refreshContent());
        Button capture = new Button(toolbar, SWT.PUSH);
        capture.setText("Capture screenshot");
        capture.addListener(SWT.Selection, e -> captureScreenshot());
        Button tree = new Button(toolbar, SWT.PUSH);
        tree.setText("Load accessibility tree");
        tree.addListener(SWT.Selection, e -> loadTree());
        Button clear = new Button(toolbar, SWT.PUSH);
        clear.setText("Clear local preview");
        clear.addListener(SWT.Selection, e -> clearPreview());

        Group statusGroup = new Group(root, SWT.NONE);
        statusGroup.setText("Desktop / active application");
        statusGroup.setLayout(new GridLayout(1, false));
        statusGroup.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        capabilitiesLabel = label(statusGroup, "Checking desktop capabilities…");
        displaysLabel = label(statusGroup, "Displays: —");
        activeWindowLabel = label(statusGroup, "Active window: —");

        Group windowsGroup = new Group(root, SWT.NONE);
        windowsGroup.setText("Visible / managed windows");
        windowsGroup.setLayout(new GridLayout(1, false));
        GridData windowsData = new GridData(SWT.FILL, SWT.FILL, true, true);
        windowsData.heightHint = 130;
        windowsGroup.setLayoutData(windowsData);
        windowTable = new Table(windowsGroup, SWT.BORDER | SWT.FULL_SELECTION | SWT.SINGLE
                | SWT.V_SCROLL | SWT.H_SCROLL);
        windowTable.setHeaderVisible(true);
        windowTable.setLinesVisible(true);
        addColumn("Window id", 110);
        addColumn("Application", 120);
        addColumn("Title", 260);
        addColumn("PID", 65);
        addColumn("Bounds", 160);
        addColumn("State", 170);
        windowTable.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        windowTable.addListener(SWT.Selection, e -> {
            TableItem[] selected = windowTable.getSelection();
            selectedWindowId = selected.length == 0 ? ""
                    : String.valueOf(selected[0].getData());
        });

        Group screenshotGroup = new Group(root, SWT.NONE);
        screenshotGroup.setText("Screenshot preview (visual capture)");
        screenshotGroup.setLayout(new GridLayout(1, false));
        screenshotGroup.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        screenshotInfo = label(screenshotGroup,
                "No screenshot captured in this view yet. Use Capture screenshot.");
        screenshotLabel = new Label(screenshotGroup, SWT.CENTER | SWT.BORDER);
        GridData shotData = new GridData(SWT.FILL, SWT.FILL, true, true);
        shotData.heightHint = 260;
        screenshotLabel.setLayoutData(shotData);
        screenshotLabel.setText("(no preview)");

        Group treeGroup = new Group(root, SWT.NONE);
        treeGroup.setText("Accessibility tree (semantic, bounded)");
        treeGroup.setLayout(new GridLayout(1, false));
        GridData treeData = new GridData(SWT.FILL, SWT.FILL, true, true);
        treeData.heightHint = 170;
        treeGroup.setLayoutData(treeData);
        treeText = new StyledText(treeGroup, SWT.BORDER | SWT.V_SCROLL | SWT.H_SCROLL
                | SWT.READ_ONLY | SWT.MULTI);
        treeText.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        treeText.setText("Load the accessibility tree for the active or selected window.");

        Group actionGroup = new Group(root, SWT.NONE);
        actionGroup.setText("Automation status (last operation)");
        actionGroup.setLayout(new GridLayout(1, false));
        actionGroup.setLayoutData(new GridData(SWT.FILL, SWT.BOTTOM, true, false));
        lastActionLabel = label(actionGroup, "Last action: —");
        verificationLabel = label(actionGroup, "Strategy / verification: —");
        errorLabel = label(actionGroup, "Last error: —");

        getViewSite().getActionBars().getToolBarManager().add(new org.eclipse.jface.action.Action(
                "Refresh") {
            @Override
            public void run() {
                refreshContent();
            }
        });
        refreshContent();
    }

    private Label label(Composite parent, String text) {
        Label label = new Label(parent, SWT.NONE | SWT.WRAP);
        label.setText(text);
        GridData data = new GridData(SWT.FILL, SWT.TOP, true, false);
        label.setLayoutData(data);
        return label;
    }

    private void addColumn(String title, int width) {
        TableColumn column = new TableColumn(windowTable, SWT.LEFT);
        column.setText(title);
        column.setWidth(width);
    }

    private String sessionId() {
        try {
            var session = RuntimeConnection.instance().activeSession();
            return session == null ? "" : session.getId();
        } catch (RuntimeException e) {
            return "";
        }
    }

    @Override
    public void refreshContent() {
        Ui.async(() -> {
            if (!RuntimeConnection.instance().isUsableForRequests()) {
                setText(capabilitiesLabel, "Backend connection is not ready.");
                return;
            }
            String sid = sessionId();
            Ui.run(RuntimeConnection.instance().api().desktopStatus(sid),
                    this::renderStatus, "desktop status");
        });
    }

    private void captureScreenshot() {
        String sid = sessionId();
        Ui.run(RuntimeConnection.instance().api().desktopScreenshot(sid, 1000, 620),
                this::renderScreenshot, "desktop screenshot");
    }

    private void loadTree() {
        String sid = sessionId();
        String windowId = selectedWindowId == null ? "" : selectedWindowId;
        Ui.run(RuntimeConnection.instance().api().desktopTree(sid, windowId),
                this::renderTree, "desktop accessibility tree");
    }

    private void renderStatus(JsonNode status) {
        if (root == null || root.isDisposed()) {
            return;
        }
        try {
            lastStatusJson = status == null ? "" : status.toString();
            JsonNode caps = status.path("capabilities");
            String backend = caps.path("backend").asText("unavailable");
            String sessionType = caps.path("sessionType").asText("unknown");
            setText(capabilitiesLabel, "Desktop: " + (caps.path("desktopAvailable").asBoolean()
                    ? "available" : "unavailable")
                    + " · backend=" + backend
                    + " · session=" + sessionType
                    + " · screenshot=" + caps.path("screenshotAvailable").asBoolean()
                    + " · input=" + caps.path("inputAvailable").asBoolean()
                    + " · windows=" + caps.path("windowManagementAvailable").asBoolean()
                    + " · accessibility=" + caps.path("accessibilityAvailable").asBoolean()
                    + " · enabled=" + caps.path("enabled").asBoolean()
                    + (caps.path("limitations").isArray()
                    && caps.path("limitations").size() > 0
                    ? " · limitations=" + caps.path("limitations") : ""));
            setText(displaysLabel, "Displays: " + status.path("displays").size()
                    + " · windows: " + status.path("windows").size()
                    + " · " + status.path("timestamp").asText(""));
            JsonNode active = status.path("activeWindow");
            if (active.isNull() || active.isMissingNode() || active.isEmpty()) {
                setText(activeWindowLabel, "Active window: none");
            } else {
                setText(activeWindowLabel, "Active window: " + active.path("id").asText("")
                        + " · " + active.path("application").asText("")
                        + " · " + active.path("title").asText("")
                        + " · " + active.path("bounds"));
            }
            windowTable.removeAll();
            for (JsonNode w : status.path("windows")) {
                TableItem item = new TableItem(windowTable, SWT.NONE);
                item.setText(new String[]{
                        w.path("id").asText(""),
                        w.path("application").asText(""),
                        w.path("title").asText(""),
                        String.valueOf(w.path("pid").asInt()),
                        w.path("bounds").toString(),
                        (w.path("active").asBoolean() ? "active " : "")
                                + (w.path("minimized").asBoolean() ? "minimized " : "")
                                + (w.path("maximized").asBoolean() ? "maximized " : "")
                                + (w.path("visible").asBoolean() ? "visible" : "hidden")});
                item.setData(w.path("id").asText(""));
            }
            JsonNode ctx = status.path("sessionContext");
            if (ctx.isObject()) {
                setText(lastActionLabel, "Last action: "
                        + ctx.path("lastOperation").asText("—")
                        + " · element refs: " + ctx.path("elementReferenceCount").asInt(0)
                        + " · active window: " + ctx.path("activeWindowId").asText(""));
                setText(verificationLabel, "Strategy / verification: "
                        + ctx.path("lastStrategy").asText("—") + " / "
                        + ctx.path("lastVerification").asText("—"));
                setText(errorLabel, "Last error: "
                        + (ctx.path("lastError").asText("").isBlank() ? "none"
                        : ctx.path("lastError").asText("")));
                JsonNode selected = ctx.path("selectedElement");
                if (selected.isObject()) {
                    setText(lastActionLabel, lastActionLabel.getText()
                            + " · selected element: " + selected.path("role").asText("")
                            + " '" + selected.path("name").asText("") + "' ["
                            + selected.path("ref").asText("") + "]");
                }
            } else {
                setText(lastActionLabel, "Last action: — (select a session to see "
                        + "session-scoped automation state)");
                setText(verificationLabel, "Strategy / verification: —");
                setText(errorLabel, "Last error: none");
            }
        } catch (RuntimeException e) {
            setText(errorLabel, "Failed to render desktop status: " + e.getMessage());
        }
    }

    private void renderScreenshot(JsonNode screenshot) {
        if (root == null || root.isDisposed()) {
            return;
        }
        try {
            String encoded = screenshot.path("imageBase64").asText("");
            if (encoded.isBlank()) {
                setText(screenshotInfo, "No image data returned by backend.");
                return;
            }
            byte[] bytes = Base64.getDecoder().decode(encoded);
            Display display = screenshotLabel.getDisplay();
            Image image = new Image(display, new ByteArrayInputStream(bytes));
            Image previous = screenshotImage;
            screenshotImage = image;
            screenshotLabel.setImage(image);
            screenshotLabel.setText("");
            if (previous != null && !previous.isDisposed()) {
                previous.dispose();
            }
            setText(screenshotInfo, "Screenshot " + screenshot.path("width").asInt()
                    + "×" + screenshot.path("height").asInt()
                    + " · " + screenshot.path("bytes").asInt() + " bytes"
                    + " · capture " + screenshot.path("captureMs").asInt() + " ms"
                    + " · strategy=" + screenshot.path("strategy").asText("visual_capture")
                    + " · sha256=" + screenshot.path("sha256").asText(""));
        } catch (RuntimeException e) {
            setText(screenshotInfo, "Failed to render screenshot: " + e.getMessage());
        }
    }

    private void renderTree(JsonNode tree) {
        if (root == null || root.isDisposed()) {
            return;
        }
        try {
            JsonNode scope = tree.path("scope");
            StringBuilder out = new StringBuilder();
            out.append("scope: application=").append(scope.path("application").asText(""))
                    .append(" pid=").append(scope.path("pid").asInt())
                    .append(" window=").append(scope.path("windowId").asText(""))
                    .append(" root=").append(scope.path("rootRole").asText(""))
                    .append(" '").append(scope.path("rootName").asText(""))
                    .append("' nodes=").append(tree.path("nodeCount").asInt())
                    .append(" truncated=").append(tree.path("truncated").asBoolean())
                    .append(" elapsed=").append(tree.path("elapsedMs").asInt()).append("ms\n");
            for (JsonNode entry : tree.path("entries")) {
                int depth = entry.path("depth").asInt();
                out.append("  ".repeat(Math.min(depth, 12)));
                out.append("[").append(entry.path("role").asText("")).append("] ");
                if (!entry.path("name").asText("").isBlank()) {
                    out.append("'").append(entry.path("name").asText("")).append("' ");
                }
                if (entry.hasNonNull("value")) {
                    String value = entry.path("value").asText("");
                    if (value.length() > 120) {
                        value = value.substring(0, 120) + "…";
                    }
                    out.append("value=\"").append(value).append("\" ");
                }
                out.append("ref=").append(entry.path("ref").asText(""))
                        .append(" states=").append(entry.path("states"))
                        .append(" actions=").append(entry.path("actions"));
                if (entry.has("bounds") && !entry.path("bounds").isNull()) {
                    out.append(" bounds=").append(entry.path("bounds"));
                }
                out.append('\n');
            }
            treeText.setText(out.toString());
        } catch (RuntimeException e) {
            treeText.setText("Failed to render accessibility tree: " + e.getMessage());
        }
    }

    private void clearPreview() {
        if (root == null || root.isDisposed()) {
            return;
        }
        if (screenshotImage != null && !screenshotImage.isDisposed()) {
            screenshotImage.dispose();
            screenshotImage = null;
        }
        screenshotLabel.setImage(null);
        screenshotLabel.setText("(no preview)");
        setText(screenshotInfo, "Local preview cleared (durable session attachments are not deleted).");
        treeText.setText("Accessibility tree cleared from view.");
    }

    private static void setText(Label label, String text) {
        if (label != null && !label.isDisposed()) {
            label.setText(text == null ? "" : text);
            label.getParent().layout(true, true);
        }
    }

    @Override
    public void setFocus() {
        if (windowTable != null && !windowTable.isDisposed()) {
            windowTable.setFocus();
        }
    }

    @Override
    public void dispose() {
        if (screenshotImage != null && !screenshotImage.isDisposed()) {
            screenshotImage.dispose();
            screenshotImage = null;
        }
        super.dispose();
    }
}
