package eu.kalafatic.evocode.ui.views;

import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.ui.RuntimeConnection;
import eu.kalafatic.evocode.ui.SelectionSupport;
import eu.kalafatic.evocode.ui.Ui;
import org.eclipse.jface.action.Action;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.eclipse.ui.part.ViewPart;

import java.util.List;

/**
 * Sessions view: the same persisted sessions as Web/Headless. Opening a session makes
 * it the active session and starts its SSE stream.
 */
public final class SessionsView extends ViewPart implements Ui.Refreshable {

    private Tree tree;

    @Override
    public void createPartControl(Composite parent) {
        tree = new Tree(parent, SWT.BORDER | SWT.V_SCROLL | SWT.MULTI);
        getViewSite().getActionBars().getToolBarManager().add(new Action("Refresh") {
            @Override
            public void run() {
                refreshContent();
            }
        });
        getViewSite().getActionBars().getToolBarManager().add(new Action("New session…") {
            @Override
            public void run() {
                openNewSessionDialog();
            }
        });
        tree.addListener(SWT.MouseDoubleClick, event -> {
            TreeItem[] selection = tree.getSelection();
            if (selection.length > 0 && selection[0].getData() instanceof Session session) {
                openSession(session);
            }
        });
        hookContextMenu();
        SelectionSupport.installRightClickSelection(tree);
        refreshContent();
    }

    private void openSession(Session session) {
        SessionActions.open(session);
    }

    /** Context menu for session items: open/rename single; delete/cancel selection. */
    private void hookContextMenu() {
        org.eclipse.jface.action.MenuManager manager =
                new org.eclipse.jface.action.MenuManager();
        manager.setRemoveAllWhenShown(true);
        manager.addMenuListener(menu -> {
            List<Session> selected = SelectionSupport.selectedTreeData(tree, Session.class);
            if (selected.isEmpty()) {
                menu.add(new Action("Refresh") {
                    @Override
                    public void run() {
                        refreshContent();
                    }
                });
                return;
            }
            Session session = selected.size() == 1 ? selected.get(0) : null;
            if (session != null) {
                menu.add(new Action("Open") {
                    @Override
                    public void run() {
                        openSession(session);
                    }
                });
                menu.add(new Action("Rename\u2026") {
                    @Override
                    public void run() {
                        SessionActions.rename(tree.getShell(), session,
                                SessionsView.this::refreshContent);
                    }
                });
            }
            menu.add(new Action(selected.size() == 1 ? "Delete"
                    : "Delete " + selected.size() + " Sessions\u2026") {
                @Override
                public void run() {
                    SessionActions.deleteMany(tree.getShell(), selected,
                            SessionsView.this::refreshContent);
                }
            });
            boolean running = selected.stream().anyMatch(s -> s.getState()
                    == eu.kalafatic.evocode.core.model.SessionState.RUNNING);
            if (running) {
                menu.add(new Action("Cancel execution") {
                    @Override
                    public void run() {
                        SessionActions.cancelMany(selected,
                                SessionsView.this::refreshContent);
                    }
                });
            }
            menu.add(new org.eclipse.jface.action.Separator());
            menu.add(new Action("CLEAN\u2026") {
                @Override
                public void run() {
                    eu.kalafatic.evocode.ui.clean.CleanSupport.run(tree.getShell(),
                            "SESSIONS_CHATS");
                }
            });
        });
        tree.setMenu(manager.createContextMenu(tree));
    }

    private void openNewSessionDialog() {
        Ui.run(RuntimeConnection.instance().api().listWorkspaces(), workspaces -> {
            if (workspaces.isEmpty()) {
                Ui.log("error", "create a workspace first");
                return;
            }
            NewSessionDialog dialog = new NewSessionDialog(tree.getShell());
            if (dialog.open() == org.eclipse.jface.dialogs.Dialog.OK) {
                RuntimeConnection.instance().api().createSession(dialog.title(),
                                workspaces.get(0).id(), dialog.runtimeId(),
                                dialog.modelId(), null)
                        .whenComplete((session, throwable) -> Ui.async(() -> {
                            if (throwable != null) {
                                Ui.log("error", "create session failed: "
                                        + throwable.getMessage());
                                return;
                            }
                            openSession(session);
                            refreshContent();
                        }));
            }
        }, "list workspaces");
    }

    @Override
    public void refreshContent() {
        Ui.async(() -> {
            tree.removeAll();
            if (!RuntimeConnection.instance().isUsableForRequests()) {
                TreeItem error = new TreeItem(tree, SWT.NONE);
                error.setText("(backend connection " + RuntimeConnection.instance()
                        .state().name() + " — open the Connection view to fix)");
                return;
            }
            Ui.run(RuntimeConnection.instance().api().listWorkspaces(), workspaces -> {
                if (workspaces.isEmpty()) {
                    TreeItem empty = new TreeItem(tree, SWT.NONE);
                    empty.setText("(no workspaces — create one in the Workspace "
                            + "Explorer)");
                    return;
                }
                for (var workspace : workspaces) {
                    TreeItem workspaceItem = new TreeItem(tree, SWT.NONE);
                    workspaceItem.setText(workspace.name());
                    Ui.run(RuntimeConnection.instance().api().listSessions(workspace.id()),
                            sessions -> {
                                if (sessions.isEmpty()) {
                                    TreeItem empty = new TreeItem(workspaceItem, SWT.NONE);
                                    empty.setText("(no sessions — \"New session…\")");
                                }
                                for (Session session : sessions) {
                                    TreeItem item = new TreeItem(workspaceItem, SWT.NONE);
                                    item.setText((session.getTitle() + "  ["
                                            + session.getState() + "]"));
                                    item.setData(session);
                                }
                                workspaceItem.setExpanded(true);
                            }, "list sessions");
                }
            }, "list workspaces");
        });
    }

    @Override
    public void setFocus() {
        tree.setFocus();
    }
}
