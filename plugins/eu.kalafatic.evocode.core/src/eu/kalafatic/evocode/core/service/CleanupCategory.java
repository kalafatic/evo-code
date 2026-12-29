package eu.kalafatic.evocode.core.service;

/** Categories reported and cleaned by the unified CLEAN operation. */
public enum CleanupCategory {
    SETTINGS("Settings"),
    SESSIONS("Sessions"),
    CHATS("Chats"),
    PROJECTS("Projects"),
    REPOSITORY_REGISTRATIONS("Repository registrations"),
    EVO_MODEL_REGISTRATIONS("EVO model registrations"),
    EVO_MODEL_ARTIFACTS("EVO model artifacts"),
    CACHES("Caches");

    private final String label;

    CleanupCategory(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
