package eu.kalafatic.evocode.ui.views;

import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.ui.FormFields;
import eu.kalafatic.evocode.ui.RuntimeConnection;
import eu.kalafatic.evocode.ui.Ui;
import eu.kalafatic.evocode.ui.UiPreferences;
import org.eclipse.swt.SWT;
import org.eclipse.swt.events.SelectionAdapter;
import org.eclipse.swt.events.SelectionEvent;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Dialog to add a repository to a workspace through the backend API.
 *
 * <p>The target workspace is selectable, so the dialog is useful with multiple
 * workspaces. The local path can be chosen with the native directory chooser.</p>
 */
public final class AddRepositoryDialog
        extends org.eclipse.jface.dialogs.Dialog {

    private static final String PREF_NAME = "repo.name";
    private static final String PREF_PATH = "repo.path";
    private static final String PREF_REMOTE = "repo.remote";

    private final List<Workspace> workspaces;
    private final Workspace initialWorkspace;
    private Combo workspaceCombo;
    private Text nameText;
    private Text pathText;
    private Text remoteText;
    private Button readOnlyButton;

    public AddRepositoryDialog(Shell shell, Workspace workspace) {
        this(shell, List.of(workspace), workspace);
    }

    public AddRepositoryDialog(Shell shell, List<Workspace> workspaces,
                               Workspace initialWorkspace) {
        super(shell);
        if (workspaces == null || workspaces.isEmpty()) {
            throw new IllegalArgumentException("At least one workspace is required");
        }
        this.workspaces = List.copyOf(workspaces);
        this.initialWorkspace = initialWorkspace != null
                ? initialWorkspace : this.workspaces.get(0);
    }

    @Override
    protected Composite createDialogArea(Composite parent) {
        Composite area = (Composite) super.createDialogArea(parent);
        area.setLayout(new GridLayout(3, false));

        FormFields.required(area, "Workspace");
        workspaceCombo = new Combo(area, SWT.READ_ONLY);
        workspaceCombo.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1));
        workspaceCombo.setToolTipText("Workspace that will own the repository.");
        for (Workspace workspace : workspaces) {
            workspaceCombo.add(workspace.name());
        }
        int initialIndex = workspaces.indexOf(initialWorkspace);
        workspaceCombo.select(initialIndex >= 0 ? initialIndex : 0);

        FormFields.required(area, "Name");
        nameText = new Text(area, SWT.BORDER);
        nameText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1));
        nameText.setToolTipText("Short name for this repository inside the workspace.");
        nameText.setText(orEmpty(UiPreferences.get(initialWorkspace.id(), PREF_NAME)));

        FormFields.required(area, "Local path");
        pathText = new Text(area, SWT.BORDER);
        pathText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        pathText.setToolTipText("Server-side repository directory on this machine.");
        pathText.setText(orEmpty(UiPreferences.get(initialWorkspace.id(), PREF_PATH)));
        pathText.addModifyListener(event -> deriveNameFromPath());
        Button browse = new Button(area, SWT.PUSH);
        browse.setText("Browse\u2026");
        browse.setToolTipText("Select the repository directory with the native chooser.");
        browse.addListener(SWT.Selection, event -> browseForPath());

        FormFields.optional(area, "Remote URL");
        remoteText = new Text(area, SWT.BORDER);
        remoteText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1));
        remoteText.setToolTipText("Optional upstream remote URL (git).");
        remoteText.setText(orEmpty(UiPreferences.get(initialWorkspace.id(), PREF_REMOTE)));

        readOnlyButton = new Button(area, SWT.CHECK);
        readOnlyButton.setText("Read-only repository");
        readOnlyButton.setToolTipText("When checked, the repository rejects mutations.");
        readOnlyButton.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false, 3, 1));

        workspaceCombo.addSelectionListener(new SelectionAdapter() {
            @Override
            public void widgetSelected(SelectionEvent event) {
                Workspace workspace = selectedWorkspace();
                nameText.setText(orEmpty(UiPreferences.get(workspace.id(), PREF_NAME)));
                pathText.setText(orEmpty(UiPreferences.get(workspace.id(), PREF_PATH)));
                remoteText.setText(orEmpty(UiPreferences.get(workspace.id(), PREF_REMOTE)));
            }
        });

        FormFields.hint(area, "Name and local path are required. The last used values "
                + "for the selected workspace are pre-filled.", 3);

        return area;
    }

    private void browseForPath() {
        DirectoryDialog dialog = new DirectoryDialog(getShell(), SWT.OPEN);
        dialog.setText("Select repository folder");
        dialog.setMessage("Choose the local repository directory.");
        String current = pathText.getText().trim();
        if (!current.isEmpty()) {
            try {
                Path path = Path.of(current);
                if (Files.isDirectory(path)) {
                    dialog.setFilterPath(path.toAbsolutePath().toString());
                }
            } catch (RuntimeException ignored) {
                // keep the platform default location
            }
        }
        String selected = dialog.open();
        if (selected != null) {
            pathText.setText(selected);
            deriveNameFromPath();
        }
    }

    /** Derives a repository name from the last path segment when none is typed. */
    private void deriveNameFromPath() {
        if (!nameText.getText().trim().isEmpty()) {
            return;
        }
        String path = pathText.getText().trim();
        int separator = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        if (separator >= 0 && separator < path.length() - 1) {
            nameText.setText(path.substring(separator + 1));
        }
    }

    @Override
    protected void configureShell(Shell shell) {
        super.configureShell(shell);
        shell.setText("Add repository");
    }

    /** The workspace selected in the combo (falls back to the initial workspace). */
    private Workspace selectedWorkspace() {
        int index = workspaceCombo.getSelectionIndex();
        return index >= 0 && index < workspaces.size()
                ? workspaces.get(index) : initialWorkspace;
    }

    @Override
    protected void okPressed() {
        Workspace workspace = selectedWorkspace();
        String name = nameText.getText().trim();
        String path = pathText.getText().trim();
        String remote = remoteText.getText().trim();
        if (name.isEmpty()) {
            Ui.log("error", "Repository name is required.");
            return;
        }
        if (path.isEmpty()) {
            Ui.log("error", "Local path is required for the repository.");
            return;
        }
        RuntimeConnection.instance().api().addRepository(workspace.id(),
                        name, path, remote, readOnlyButton.getSelection())
                .whenComplete((updated, throwable) -> Ui.async(() -> {
                    if (getShell() == null || getShell().isDisposed()) {
                        return;
                    }
                    if (throwable != null) {
                        Ui.log("error", "add repository failed: " + throwable.getMessage());
                        return;
                    }
                    // Save only after a successful operation.
                    UiPreferences.put(workspace.id(), PREF_NAME, name);
                    UiPreferences.put(workspace.id(), PREF_PATH, path);
                    UiPreferences.put(workspace.id(), PREF_REMOTE, remote);
                    Ui.log("Repository '" + name + "' added to "
                            + workspace.name());
                    close();
                }));
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
