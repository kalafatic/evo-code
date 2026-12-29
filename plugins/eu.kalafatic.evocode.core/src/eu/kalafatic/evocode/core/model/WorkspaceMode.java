package eu.kalafatic.evocode.core.model;

/** Where a workspace physically lives relative to the accessing client. */
public enum WorkspaceMode {
    /** Workspace on the local machine, accessed by the local runtime. */
    LOCAL,

    /** Workspace on a remote EVO-Code headless server. */
    REMOTE
}
