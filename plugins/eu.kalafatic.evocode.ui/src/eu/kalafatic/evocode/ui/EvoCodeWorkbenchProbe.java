package eu.kalafatic.evocode.ui;

/** Test/runtime probe: set by the workbench window advisor during startup. */
public final class EvoCodeWorkbenchProbe {

    /** True once the EVO-Code main window advisor ran. */
    public static volatile boolean windowAdvisorCalled;

    private EvoCodeWorkbenchProbe() {
    }
}
