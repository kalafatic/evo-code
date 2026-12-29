package eu.kalafatic.evocode.ui.clean;

import com.fasterxml.jackson.databind.JsonNode;
import eu.kalafatic.evocode.ui.RuntimeConnection;
import eu.kalafatic.evocode.ui.Ui;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;

/**
 * RCP CLEAN surface: requests the same backend preview/execute API as the web UI,
 * presents the preview table and exact item details, requires explicit confirmation,
 * then shows the cleanup report. All destructive work stays in the shared backend
 * cleanup service.
 */
public final class CleanSupport {

    private CleanSupport() {
    }

    public static void run(Shell parent, String scope) {
        String effectiveScope = scope == null || scope.isBlank() ? "GLOBAL" : scope;
        RuntimeConnection.instance().api().cleanPreview(effectiveScope)
                .whenComplete((preview, error) -> Ui.async(() -> {
                    if (error != null) {
                        Ui.log("error", "CLEAN preview failed: " + rootMessage(error));
                        MessageDialog.openError(parent, "CLEAN",
                                "CLEAN preview failed: " + rootMessage(error));
                        return;
                    }
                    CleanPreviewDialog dialog = new CleanPreviewDialog(parent, preview);
                    if (dialog.open() != Dialog.OK) {
                        return;
                    }
                    String operationId = preview.path("operationId").asText("");
                    String previewScope = preview.path("scope").asText(effectiveScope);
                    int blocked = 0;
                    for (JsonNode category : preview.path("categories")) {
                        blocked += category.path("blocked").asInt(0);
                    }
                    // CLEAN removes blocked session/workspace/chats/cache metadata as well;
                    // user source repositories and Git working trees are never deleted.
                    final boolean forceDelete = blocked > 0;
                    RuntimeConnection.instance().api()
                            .cleanExecute(operationId, previewScope, true, forceDelete)
                            .whenComplete((result, execError) -> Ui.async(() -> {
                                if (execError != null) {
                                    Ui.log("error", "CLEAN execution failed: "
                                            + rootMessage(execError));
                                    MessageDialog.openError(parent, "CLEAN",
                                            "CLEAN execution failed: "
                                                    + rootMessage(execError));
                                    return;
                                }
                                MessageDialog.openInformation(parent, "CLEAN complete",
                                        reportText(result));
                                Ui.log("clean", "CLEAN " + (forceDelete ? "FORCE " : "")
                                        + operationId + " -> "
                                        + result.path("status").asText(""));
                                Ui.refreshAll();
                            }));
                }));
    }

    private static String reportText(JsonNode result) {
        StringBuilder text = new StringBuilder();
        text.append("Status: ").append(result.path("status").asText("")).append('\n');
        text.append("Operation: ").append(result.path("operationId").asText(""))
                .append('\n');
        text.append("Manifest: ").append(result.path("manifestPath").asText(""))
                .append("\n\n");
        int failed = 0;
        for (JsonNode item : result.path("items")) {
            if ("FAILED".equals(item.path("result").asText())) {
                failed++;
                text.append("FAILED [").append(item.path("category").asText())
                        .append("] ").append(item.path("objectId").asText())
                        .append(" — ").append(item.path("failureReason").asText(""))
                        .append('\n');
            }
        }
        if (failed == 0) {
            text.append("All planned deletions completed; no failures recorded.");
        }
        return text.toString();
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName()
                : current.getMessage();
    }

    private static final class CleanPreviewDialog extends Dialog {

        private final JsonNode preview;

        CleanPreviewDialog(Shell parent, JsonNode preview) {
            super(parent);
            this.preview = preview;
        }

        @Override
        protected void configureShell(Shell shell) {
            super.configureShell(shell);
            shell.setText("CLEAN preview — " + preview.path("scope").asText("GLOBAL"));
        }

        @Override
        protected boolean isResizable() {
            return true;
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            area.setLayout(new GridLayout(1, false));

            Label header = new Label(area, SWT.WRAP);
            header.setText("Review the cleanup preview. Nothing has been deleted yet. "
                    + "Confirm to execute CLEAN for scope "
                    + preview.path("scope").asText("GLOBAL") + ".");
            GridData headerData = new GridData(SWT.FILL, SWT.TOP, true, false);
            headerData.widthHint = 760;
            header.setLayoutData(headerData);

            Table table = new Table(area, SWT.BORDER | SWT.FULL_SELECTION);
            table.setHeaderVisible(true);
            table.setLinesVisible(true);
            GridData tableData = new GridData(SWT.FILL, SWT.TOP, true, false);
            tableData.heightHint = 190;
            table.setLayoutData(tableData);
            for (String title : new String[] { "Category", "Found", "Retained",
                    "To delete", "Blocked", "Excluded" }) {
                new TableColumn(table, SWT.LEFT).setText(title);
            }
            StringBuilder details = new StringBuilder();
            for (JsonNode category : preview.path("categories")) {
                TableItem row = new TableItem(table, SWT.NONE);
                row.setText(0, category.path("category").asText());
                row.setText(1, String.valueOf(category.path("found").asInt()));
                row.setText(2, String.valueOf(category.path("retained").asInt()));
                row.setText(3, String.valueOf(category.path("toDelete").asInt()));
                row.setText(4, String.valueOf(category.path("blocked").asInt()));
                row.setText(5, String.valueOf(category.path("excluded").asInt()));
                for (JsonNode item : category.path("items")) {
                    details.append('[').append(item.path("action").asText()).append("] ")
                            .append(item.path("category").asText()).append('/')
                            .append(item.path("subCategory").asText()).append("  id=")
                            .append(item.path("objectId").asText()).append("  location=")
                            .append(item.path("location").asText());
                    long size = item.path("sizeBytes").asLong(0);
                    if (size > 0) {
                        details.append("  size=").append(size).append(" bytes");
                    }
                    String reason = item.path("reason").asText("");
                    if (!reason.isBlank()) {
                        details.append("  reason=").append(reason);
                    }
                    details.append('\n');
                }
            }
            for (int i = 0; i < table.getColumnCount(); i++) {
                table.getColumn(i).pack();
            }
            Label detailsLabel = new Label(area, SWT.NONE);
            detailsLabel.setText("Exact objects and reasons (IDs, locations, sizes, blocked/excluded resources):");
            Text detailText = new Text(area, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL
                    | SWT.H_SCROLL | SWT.READ_ONLY);
            GridData detailData = new GridData(SWT.FILL, SWT.FILL, true, true);
            detailData.heightHint = 220;
            detailData.widthHint = 760;
            detailText.setLayoutData(detailData);
            detailText.setText(details.toString());
            return area;
        }
    }
}
