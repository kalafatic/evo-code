package eu.kalafatic.evocode.inference.ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Multi-selection and right-click helpers for the presentation-only inference panels. */
final class SwtSelectionSupport {

    private SwtSelectionSupport() {
    }

    static void installRightClickSelection(Table table) {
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
            Event selection = new Event();
            selection.widget = table;
            selection.display = table.getDisplay();
            selection.type = SWT.Selection;
            table.notifyListeners(SWT.Selection, selection);
        });
    }

    static void installRightClickSelection(Tree tree) {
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
            Event selection = new Event();
            selection.widget = tree;
            selection.display = tree.getDisplay();
            selection.type = SWT.Selection;
            tree.notifyListeners(SWT.Selection, selection);
        });
    }

    static List<String> selectedTableStringData(Table table) {
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        for (TableItem item : table.getSelection()) {
            if (item.getData() instanceof String value && !value.isBlank()) {
                selected.add(value);
            }
        }
        return new ArrayList<>(selected);
    }

    static <T> List<T> selectedTableData(Table table, Class<T> type) {
        LinkedHashSet<T> selected = new LinkedHashSet<>();
        for (TableItem item : table.getSelection()) {
            if (type.isInstance(item.getData())) {
                selected.add(type.cast(item.getData()));
            }
        }
        return new ArrayList<>(selected);
    }
}
