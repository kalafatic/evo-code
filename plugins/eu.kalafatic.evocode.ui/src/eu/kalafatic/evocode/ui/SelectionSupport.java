package eu.kalafatic.evocode.ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Shared multi-selection helpers for SWT tree/table views. Keeps right-click
 * selection behaviour consistent: right-clicking an unselected row selects only
 * that row; right-clicking a row that is already part of a multi-selection keeps
 * the whole selection so bulk context actions operate on every selected item.
 */
public final class SelectionSupport {

    private SelectionSupport() {
    }

    public static void installRightClickSelection(Tree tree) {
        tree.addListener(SWT.MouseDown, event -> {
            if (event.button != 3) {
                return;
            }
            TreeItem item = tree.getItem(new Point(event.x, event.y));
            if (item == null) {
                return;
            }
            for (TreeItem selected : tree.getSelection()) {
                if (selected == item) {
                    return;
                }
            }
            tree.setSelection(item);
            notifySelection(tree);
        });
    }

    public static void installRightClickSelection(Table table) {
        table.addListener(SWT.MouseDown, event -> {
            if (event.button != 3) {
                return;
            }
            TableItem item = table.getItem(new Point(event.x, event.y));
            if (item == null) {
                return;
            }
            for (TableItem selected : table.getSelection()) {
                if (selected == item) {
                    return;
                }
            }
            table.setSelection(item);
            notifySelection(table);
        });
    }

    private static void notifySelection(Control control) {
        Event selection = new Event();
        selection.widget = control;
        selection.display = control.getDisplay();
        selection.type = SWT.Selection;
        control.notifyListeners(SWT.Selection, selection);
    }

    /** Returns selected tree item data of the requested type, preserving selection order. */
    public static <T> List<T> selectedTreeData(Tree tree, Class<T> type) {
        LinkedHashSet<T> selected = new LinkedHashSet<>();
        for (TreeItem item : tree.getSelection()) {
            Object data = item.getData();
            if (type.isInstance(data)) {
                selected.add(type.cast(data));
            }
        }
        return new ArrayList<>(selected);
    }

    /** Returns selected table item data of the requested type, preserving selection order. */
    public static <T> List<T> selectedTableData(Table table, Class<T> type) {
        LinkedHashSet<T> selected = new LinkedHashSet<>();
        for (TableItem item : table.getSelection()) {
            Object data = item.getData();
            if (type.isInstance(data)) {
                selected.add(type.cast(data));
            }
        }
        return new ArrayList<>(selected);
    }

    /** Human-readable bounded list for confirmation dialogs and status messages. */
    public static String summarize(List<String> names) {
        if (names == null || names.isEmpty()) {
            return "";
        }
        int limit = 6;
        if (names.size() <= limit) {
            return String.join(", ", names);
        }
        return String.join(", ", names.subList(0, limit)) + ", … (+"
                + (names.size() - limit) + " more)";
    }
}
