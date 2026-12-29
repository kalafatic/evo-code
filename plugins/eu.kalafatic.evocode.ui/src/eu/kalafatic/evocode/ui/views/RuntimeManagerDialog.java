package eu.kalafatic.evocode.ui.views;

import com.fasterxml.jackson.databind.JsonNode;
import eu.kalafatic.evocode.ui.RuntimeConnection;
import eu.kalafatic.evocode.ui.SelectionSupport;
import eu.kalafatic.evocode.ui.Ui;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Runtime Manager: the guided runtime administration dialog. Basic operations
 * (add, test, enable/disable, set default, remove, scan) are one click each;
 * provider internals stay in the backend and the runtime edit dialog.
 */
public final class RuntimeManagerDialog extends Dialog {

    private Table table;
    private Label status;
    private final List<JsonNode> runtimes = new ArrayList<>();

    public RuntimeManagerDialog(Shell parent) {
        super(parent);
    }

    @Override
    protected void configureShell(Shell shell) {
        super.configureShell(shell);
        shell.setText("Runtime Manager");
    }

    @Override
    protected Control createDialogArea(Composite parent) {
        Composite root = (Composite) super.createDialogArea(parent);
        root.setLayout(new GridLayout(1, false));

        table = new Table(root, SWT.BORDER | SWT.FULL_SELECTION | SWT.MULTI
                | SWT.V_SCROLL);
        table.setHeaderVisible(true);
        addColumn("Runtime", 180);
        addColumn("Type", 60);
        addColumn("Endpoint", 210);
        addColumn("Enabled", 60);
        addColumn("Default", 60);
        addColumn("Status", 130);
        GridData tableData = new GridData(GridData.FILL_BOTH);
        tableData.widthHint = 720;
        tableData.heightHint = 240;
        table.setLayoutData(tableData);
        SelectionSupport.installRightClickSelection(table);
        hookContextMenu();

        status = new Label(root, SWT.WRAP);
        status.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        Composite buttons = new Composite(root, SWT.NONE);
        buttons.setLayout(new GridLayout(8, false));
        buttons.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        addButton(buttons, "Add…", () -> {
            new RuntimeDialog(getShell(), null).open();
            refresh();
        });
        addButton(buttons, "Edit…", () -> {
            JsonNode runtime = selected();
            if (runtime != null) {
                new RuntimeDialog(getShell(), runtime).open();
                refresh();
            }
        });
        addButton(buttons, "Test", () -> {
            List<JsonNode> selected = selectedRuntimes();
            if (selected.isEmpty()) {
                return;
            }
            for (JsonNode runtime : selected) {
                String id = runtime.path("id").asText("");
                Ui.run(RuntimeConnection.instance().api().testRuntime(id),
                        result -> Ui.log(result.path("success").asBoolean()
                                ? "success" : "warning", "Runtime " + id + " test: "
                                + result.path("message").asText()), "test runtime " + id);
            }
            refresh();
        });
        addButton(buttons, "Enable/Disable", () -> {
            List<JsonNode> selected = selectedRuntimes();
            if (selected.isEmpty()) {
                return;
            }
            boolean allEnabled = selected.stream().allMatch(r -> r.path("enabled").asBoolean());
            for (JsonNode runtime : selected) {
                String id = runtime.path("id").asText("");
                Ui.run(RuntimeConnection.instance().api().setRuntimeEnabled(id,
                                !allEnabled), json -> refresh(), "toggle runtime " + id);
            }
        });
        addButton(buttons, "Set default", () -> {
            JsonNode runtime = selected();
            if (runtime != null) {
                Ui.run(RuntimeConnection.instance().api().setDefaultRuntime(
                                runtime.path("id").asText(""), null),
                        json -> {
                            Ui.log("runtime", "Default runtime: "
                                    + runtime.path("id").asText(""));
                            Ui.refreshAll();
                            refresh();
                        }, "set default runtime");
            }
        });
        addButton(buttons, "Scan local…", () -> {
            new ScanRuntimesDialog(getShell()).open();
            refresh();
        });
        addButton(buttons, "Remove", () -> removeSelectedRuntimes());
        addButton(buttons, "Refresh", this::refresh);

        refresh();
        return root;
    }

    private void addColumn(String title, int width) {
        TableColumn column = new TableColumn(table, SWT.LEFT);
        column.setText(title);
        column.setWidth(width);
    }

    private void addButton(Composite parent, String label, Runnable action) {
        Button button = new Button(parent, SWT.PUSH);
        button.setText(label);
        button.addListener(SWT.Selection, event -> action.run());
    }

    private void hookContextMenu() {
        org.eclipse.jface.action.MenuManager manager =
                new org.eclipse.jface.action.MenuManager();
        manager.setRemoveAllWhenShown(true);
        manager.addMenuListener(menu -> {
            List<JsonNode> selected = selectedRuntimes();
            if (selected.isEmpty()) {
                return;
            }
            JsonNode single = selected.size() == 1 ? selected.get(0) : null;
            if (single != null) {
                menu.add(new org.eclipse.jface.action.Action("Edit…") {
                    @Override
                    public void run() {
                        new RuntimeDialog(getShell(), single).open();
                        refresh();
                    }
                });
                menu.add(new org.eclipse.jface.action.Action("Set default") {
                    @Override
                    public void run() {
                        Ui.run(RuntimeConnection.instance().api().setDefaultRuntime(
                                        single.path("id").asText(""), null),
                                json -> {
                                    Ui.log("runtime", "Default runtime: "
                                            + single.path("id").asText(""));
                                    Ui.refreshAll();
                                    refresh();
                                }, "set default runtime");
                    }
                });
            }
            menu.add(new org.eclipse.jface.action.Action(selected.size() == 1
                    ? "Remove" : "Remove " + selected.size() + " Runtimes…") {
                @Override
                public void run() {
                    removeSelectedRuntimes();
                }
            });
        });
        table.setMenu(manager.createContextMenu(table));
    }

    private List<JsonNode> selectedRuntimes() {
        return SelectionSupport.selectedTableData(table, JsonNode.class);
    }

    private JsonNode selected() {
        List<JsonNode> selected = selectedRuntimes();
        return selected.size() == 1 ? selected.get(0) : null;
    }

    private void removeSelectedRuntimes() {
        List<JsonNode> selected = selectedRuntimes();
        if (selected.isEmpty()) {
            return;
        }
        List<String> ids = selected.stream().map(r -> r.path("id").asText("")).toList();
        String title = selected.size() == 1 ? "Remove runtime" : "Remove runtimes";
        String message = "Remove " + (selected.size() == 1 ? "the registration '"
                + ids.get(0) + "'" : selected.size() + " runtime registrations")
                + "?\n\n" + SelectionSupport.summarize(ids)
                + "\n\nModels and data on the external runtimes are untouched.";
        if (!MessageDialog.openConfirm(getShell(), title, message)) {
            return;
        }
        List<String> failures = Collections.synchronizedList(new ArrayList<>());
        List<CompletableFuture<Boolean>> operations = new ArrayList<>();
        for (String id : ids) {
            operations.add(RuntimeConnection.instance().api().deleteRuntime(id)
                    .handle((json, error) -> {
                        if (error != null) {
                            failures.add(id + " (" + error.getMessage() + ")");
                            return false;
                        }
                        return true;
                    }));
        }
        CompletableFuture.allOf(operations.toArray(new CompletableFuture[0]))
                .whenComplete((ignored, error) -> Ui.async(() -> {
                    int ok = ids.size() - failures.size();
                    if (ok > 0) {
                        Ui.log("runtime", ok + " registration(s) removed");
                    }
                    for (String failure : failures) {
                        Ui.log("error", "Runtime removal failed: " + failure);
                    }
                    refresh();
                }));
    }

    private void refresh() {
        if (!eu.kalafatic.evocode.ui.RuntimeConnection.instance().isUsableForRequests()) {
            status.setText("Backend not usable (state "
                    + eu.kalafatic.evocode.ui.RuntimeConnection.instance().state().name()
                    + ") — fix the connection, then Refresh.");
            table.removeAll();
            runtimes.clear();
            return;
        }
        status.setText("Loading runtimes…");
        Ui.run(RuntimeConnection.instance().api().runtimes(), list -> Ui.async(() -> {
            runtimes.clear();
            table.removeAll();
            for (JsonNode runtime : list) {
                runtimes.add(runtime);
                TableItem item = new TableItem(table, SWT.NONE);
                item.setText(new String[]{
                        runtime.path("name").asText(runtime.path("id").asText("")),
                        runtime.path("type").asText(""),
                        runtime.path("endpoint").asText(""),
                        runtime.path("enabled").asBoolean() ? "yes" : "no",
                        runtime.path("default").asBoolean() ? "★" : "",
                        statusText(runtime)});
            }
            status.setText(list.size() + " runtime(s) — select one or more, then use "
                    + "the buttons above. Changes apply to both RCP and Web IDE.");
        }), "list runtimes", this::showLoadFailure);
    }

    /** Failure path of the runtime list: the dialog must never spin forever. */
    private void showLoadFailure(Throwable throwable) {
        Ui.async(() -> {
            if (status == null || status.isDisposed()) {
                return;
            }
            status.setText("Failed to load runtimes: "
                    + (throwable.getMessage() == null
                    ? throwable.getClass().getSimpleName() : throwable.getMessage()));
        });
    }

    private static String statusText(JsonNode runtime) {
        JsonNode status = runtime.path("status");
        if (status.path("reachable").asBoolean()) {
            return "reachable";
        }
        String message = status.path("message").asText("");
        return message.isBlank() ? "untested" : message;
    }
}
