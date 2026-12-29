package eu.kalafatic.evocode.ui.views;

import eu.kalafatic.evocode.ui.RuntimeConnection;
import eu.kalafatic.evocode.ui.Ui;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.ui.part.ViewPart;

/**
 * Eclipse RCP view wrapper for the native EVO-Code configuration panel. The same
 * panel class renders both the RCP view and the standalone RCP screenshot harness;
 * it calls the shared EVO-Code configuration service through the common EVO-Code API.
 */
public final class EvoCodeConfigurationView extends ViewPart implements Ui.Refreshable {

    private EvoCodeConfigurationPanel panel;

    @Override
    public void createPartControl(Composite parent) {
        panel = new EvoCodeConfigurationPanel(RuntimeConnection.instance().api());
        panel.createPartControl(parent);
    }

    @Override
    public void refreshContent() {
        if (panel != null) panel.refreshContent();
    }

    @Override
    public void setFocus() {
        if (panel != null) panel.setFocus();
    }
}
