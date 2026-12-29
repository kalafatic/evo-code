package eu.kalafatic.evocode.ui.views;

import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.ui.RuntimeConnection;
import eu.kalafatic.evocode.ui.Ui;
import eu.kalafatic.evocode.ui.SelectionSupport;
import org.eclipse.jface.dialogs.InputDialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Shell;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Session lifecycle actions shared by the session views: open, rename and delete
 * use the same backend operations as the Web UI (POST /rename, DELETE) — there is
 * one implementation per operation for every surface that exposes it.
 */
final class SessionActions {

    private SessionActions() {
    }

    /** Makes the session the active session and starts its SSE stream. */
    static void open(Session session) {
        RuntimeConnection.instance().setActiveSession(session);
        Ui.connectSessionStream(session);
        Ui.log("session active: " + session.getId() + " (" + session.getState() + ")");
    }

    /** Renames a session (same operation as the Web UI rename). */
    static void rename(Shell shell, Session session, Runnable afterChange) {
        InputDialog dialog = new InputDialog(shell, "Rename session",
                "New title for " + session.getTitle() + ":", session.getTitle(), null);
        if (dialog.open() != org.eclipse.jface.dialogs.Dialog.OK) {
            return;
        }
        String title = dialog.getValue() == null ? "" : dialog.getValue().trim();
        if (title.isEmpty()) {
            return;
        }
        Ui.run(RuntimeConnection.instance().api().renameSession(session.getId(), title),
                json -> {
                    Ui.log("info", "session renamed: " + session.getId());
                    if (afterChange != null) {
                        Ui.async(afterChange);
                    }
                }, "rename session");
    }

    /** Deletes a session after confirmation (same operation as the Web UI delete). */
    static void delete(Shell shell, Session session, Runnable afterChange) {
        boolean confirmed = MessageDialog.openConfirm(shell, "Delete session",
                "Delete the session \"" + session.getTitle()
                        + "\"?\nIts message history is removed as well.");
        if (!confirmed) {
            return;
        }
        Ui.run(RuntimeConnection.instance().api().deleteSession(session.getId()),
                json -> {
                    Ui.log("info", "session deleted: " + session.getId());
                    if (afterChange != null) {
                        Ui.async(afterChange);
                    }
                }, "delete session");
    }

    /** Deletes one or more selected sessions after a single confirmation. */
    static void deleteMany(Shell shell, List<Session> sessions, Runnable afterChange) {
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        if (sessions.size() == 1) {
            delete(shell, sessions.get(0), afterChange);
            return;
        }
        List<String> titles = sessions.stream().map(Session::getTitle).toList();
        boolean confirmed = MessageDialog.openConfirm(shell, "Delete sessions",
                "Delete " + sessions.size() + " sessions?\n\n"
                        + SelectionSupport.summarize(titles)
                        + "\n\nTheir message histories are removed as well.");
        if (!confirmed) {
            return;
        }
        List<String> failures = Collections.synchronizedList(new ArrayList<>());
        List<CompletableFuture<Boolean>> operations = new ArrayList<>();
        for (Session session : sessions) {
            String title = session.getTitle();
            operations.add(RuntimeConnection.instance().api()
                    .deleteSession(session.getId())
                    .handle((json, error) -> {
                        if (error != null) {
                            Throwable cause = error;
                            while (cause.getCause() != null && cause.getCause() != cause) {
                                cause = cause.getCause();
                            }
                            failures.add(title + " (" + (cause.getMessage() == null
                                    ? cause.getClass().getSimpleName() : cause.getMessage())
                                    + ")");
                            return false;
                        }
                        return true;
                    }));
        }
        CompletableFuture.allOf(operations.toArray(new CompletableFuture[0]))
                .whenComplete((ignored, error) -> Ui.async(() -> {
                    int ok = sessions.size() - failures.size();
                    if (ok > 0) {
                        Ui.log("info", ok + " session(s) deleted");
                    }
                    for (String failure : failures) {
                        Ui.log("error", "Session delete failed: " + failure);
                    }
                    if (afterChange != null) {
                        afterChange.run();
                    }
                }));
    }

    /** Requests cancellation for all running sessions in the selection. */
    static void cancelMany(List<Session> sessions, Runnable afterChange) {
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        List<Session> running = sessions.stream()
                .filter(s -> s.getState()
                        == eu.kalafatic.evocode.core.model.SessionState.RUNNING)
                .toList();
        if (running.isEmpty()) {
            return;
        }
        List<CompletableFuture<Boolean>> operations = new ArrayList<>();
        List<String> failures = Collections.synchronizedList(new ArrayList<>());
        for (Session session : running) {
            operations.add(RuntimeConnection.instance().api()
                    .cancelSession(session.getId())
                    .handle((json, error) -> {
                        if (error != null) {
                            failures.add(session.getTitle() + " ("
                                    + error.getMessage() + ")");
                            return false;
                        }
                        return true;
                    }));
        }
        CompletableFuture.allOf(operations.toArray(new CompletableFuture[0]))
                .whenComplete((ignored, error) -> Ui.async(() -> {
                    int ok = running.size() - failures.size();
                    if (ok > 0) {
                        Ui.log("info", "Cancellation requested for " + ok
                                + " running session(s)");
                    }
                    for (String failure : failures) {
                        Ui.log("error", "Session cancel failed: " + failure);
                    }
                    if (afterChange != null) {
                        afterChange.run();
                    }
                }));
    }
}
