package eu.kalafatic.evocode.core.server;

/**
 * Lifecycle state of the EVO-Code web/API server. {@link #DISABLED} means
 * {@code webServer.enabled=false}; the server itself reports
 * STOPPED / STARTING / RUNNING / STOPPING / FAILED.
 */
public enum WebServerState {
    DISABLED,
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    FAILED
}
