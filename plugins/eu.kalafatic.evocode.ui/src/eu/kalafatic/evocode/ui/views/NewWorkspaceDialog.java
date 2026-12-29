package eu.kalafatic.evocode.ui.views;

import eu.kalafatic.evocode.ui.FormFields;
import eu.kalafatic.evocode.ui.RuntimeConnection;
import eu.kalafatic.evocode.ui.Ui;
import eu.kalafatic.evocode.ui.UiPreferences;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.jface.dialogs.InputDialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/**
 * Creates a workspace from a real folder on this machine.
 *
 * <p>The selected folder becomes the workspace root (the folder the inference
 * workspace and the explorer browse). The folder can be selected with the native
 * directory chooser, created in place, or typed manually. Optionally the same
 * folder is registered as a repository so Git operations work immediately.</p>
 *
 * <p>The folder is mandatory: the backend tree/file endpoints require a workspace
 * root path, so a name-only workspace would be unusable.</p>
 */
public final class NewWorkspaceDialog extends Dialog {

    private static final String PREF_ROOT = "workspace.root";

    private Text nameText;
    private Text pathText;
    private Button addRepositoryButton;

    public NewWorkspaceDialog(Shell shell) {
        super(shell);
    }

    @Override
    protected Composite createDialogArea(Composite parent) {
        Composite area = (Composite) super.createDialogArea(parent);
        area.setLayout(new GridLayout(3, false));

        FormFields.required(area, "Name");
        nameText = new Text(area, SWT.BORDER);
        nameText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1));
        nameText.setToolTipText("Short workspace name shown in the explorer and selectors.");

        FormFields.required(area, "Root folder");
        pathText = new Text(area, SWT.BORDER);
        pathText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        pathText.setToolTipText("Folder served as the workspace root (the folder the "
                + "explorer and inference workspace browse).");
        pathText.addModifyListener(event -> deriveNameFromPath());
        Button browse = new Button(area, SWT.PUSH);
        browse.setText("Browse\u2026");
        browse.setToolTipText("Select an existing folder with the native directory chooser.");
        browse.addListener(SWT.Selection, event -> browseForFolder());

        new org.eclipse.swt.widgets.Label(area, SWT.NONE);
        Button createFolder = new Button(area, SWT.PUSH);
        createFolder.setText("Create folder\u2026");
        createFolder.setToolTipText("Create a new folder and use it as the workspace root.");
        createFolder.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false, 2, 1));
        createFolder.addListener(SWT.Selection, event -> createFolder());

        addRepositoryButton = new Button(area, SWT.CHECK);
        addRepositoryButton.setText("Add the folder as a repository (enables Git operations)");
        addRepositoryButton.setSelection(true);
        addRepositoryButton.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false,
                false, 3, 1));

        FormFields.hint(area, "The root folder is required: the explorer and the "
                + "inference workspace browse this folder. The last used folder is "
                + "pre-filled.", 3);

        String prefill = UiPreferences.get(PREF_ROOT);
        if (prefill != null && !prefill.isBlank()) {
            pathText.setText(prefill);
            deriveNameFromPath();
        }
        return area;
    }

    private void browseForFolder() {
        DirectoryDialog dialog = new DirectoryDialog(getShell(), SWT.OPEN);
        dialog.setText("Select workspace root folder");
        dialog.setMessage("Choose the folder to use as the workspace root.");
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

    /** Picks a parent folder, asks for a name and creates the new workspace folder. */
    private void createFolder() {
        DirectoryDialog parentDialog = new DirectoryDialog(getShell(), SWT.OPEN);
        parentDialog.setText("Create workspace folder");
        parentDialog.setMessage("Select the parent folder for the new workspace folder.");
        String current = pathText.getText().trim();
        if (!current.isEmpty()) {
            try {
                Path path = Path.of(current);
                if (Files.isDirectory(path)) {
                    parentDialog.setFilterPath(path.toAbsolutePath().toString());
                }
            } catch (RuntimeException ignored) {
                // keep the platform default location
            }
        }
        String parent = parentDialog.open();
        if (parent == null) {
            return;
        }
        InputDialog nameDialog = new InputDialog(getShell(), "New folder",
                "Folder name:", "workspace", null);
        if (nameDialog.open() != OK) {
            return;
        }
        String folderName = nameDialog.getValue() == null
                ? "" : nameDialog.getValue().trim();
        if (folderName.isEmpty()) {
            return;
        }
        Path target;
        try {
            target = Path.of(parent, folderName);
        } catch (InvalidPathException e) {
            MessageDialog.openError(getShell(), "New workspace",
                    "The folder name is not valid:\n" + e.getMessage());
            return;
        }
        try {
            Files.createDirectories(target);
        } catch (IOException e) {
            MessageDialog.openError(getShell(), "New workspace",
                    "The folder could not be created:\n" + e.getMessage());
            return;
        }
        pathText.setText(target.toAbsolutePath().toString());
        if (nameText.getText().trim().isEmpty()) {
            nameText.setText(folderName);
        }
    }

    /** Derives a workspace name from the last path segment when none is typed. */
    private void deriveNameFromPath() {
        if (nameText == null || !nameText.getText().trim().isEmpty()) {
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
        shell.setText("New workspace");
    }

    @Override
    protected void okPressed() {
        String name = nameText.getText().trim();
        String pathTextValue = pathText.getText().trim();
        if (name.isEmpty()) {
            MessageDialog.openError(getShell(), "New workspace",
                    "A workspace name is required.");
            return;
        }
        if (pathTextValue.isEmpty()) {
            MessageDialog.openError(getShell(), "New workspace",
                    "A root folder is required. Use Browse\u2026 to select one.");
            return;
        }
        Path folder;
        try {
            folder = Path.of(pathTextValue).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            MessageDialog.openError(getShell(), "New workspace",
                    "The folder path is not valid:\n" + e.getMessage());
            return;
        }
        if (!Files.exists(folder)) {
            if (!MessageDialog.openQuestion(getShell(), "Create folder",
                    "The folder does not exist:\n" + folder
                            + "\n\nCreate it now?")) {
                return;
            }
            try {
                Files.createDirectories(folder);
            } catch (IOException e) {
                MessageDialog.openError(getShell(), "New workspace",
                        "The folder could not be created:\n" + e.getMessage());
                return;
            }
        } else if (!Files.isDirectory(folder)) {
            MessageDialog.openError(getShell(), "New workspace",
                    "The selected path is not a folder:\n" + folder);
            return;
        }

        final String rootPath = folder.toString();
        final Button ok = getButton(IDialogConstants.OK_ID);
        if (ok != null) {
            ok.setEnabled(false);
        }
        final boolean addRepository = addRepositoryButton.getSelection();
        RuntimeConnection.instance().api().createWorkspace(name, rootPath)
                .thenCompose(workspace -> {
                    if (!addRepository) {
                        return CompletableFuture.completedFuture(workspace);
                    }
                    return RuntimeConnection.instance().api()
                            .addRepository(workspace.id(), name, rootPath, null, false)
                            .exceptionally(error -> {
                                Ui.log("warning", "Workspace '" + workspace.name()
                                        + "' was created, but the folder could not be "
                                        + "registered as a repository: "
                                        + error.getMessage());
                                return workspace;
                            });
                })
                .whenComplete((workspace, error) -> Ui.async(() -> {
                    if (getShell() == null || getShell().isDisposed()) {
                        return;
                    }
                    if (error != null) {
                        Ui.reportFailure("create workspace", error);
                        MessageDialog.openError(getShell(), "New workspace",
                                "The workspace could not be created:\n"
                                        + error.getMessage());
                        if (ok != null && !ok.isDisposed()) {
                            ok.setEnabled(true);
                        }
                        return;
                    }
                    UiPreferences.put(PREF_ROOT, rootPath);
                    Ui.log("success", "Workspace '" + workspace.name()
                            + "' created at " + rootPath);
                    close();
                }));
    }
}
