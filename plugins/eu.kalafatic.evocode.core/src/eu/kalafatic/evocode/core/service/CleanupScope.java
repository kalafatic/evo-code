package eu.kalafatic.evocode.core.service;

import java.util.Locale;

/** Scope of a CLEAN preview/execution. GLOBAL applies the complete policy. */
public enum CleanupScope {
    GLOBAL,
    SETTINGS,
    SESSIONS_CHATS,
    PROJECTS,
    REPOSITORIES,
    EVO_MODELS;

    public boolean includes(CleanupCategory category) {
        if (category == null) {
            return false;
        }
        return switch (this) {
            case GLOBAL -> true;
            case SETTINGS -> category == CleanupCategory.SETTINGS;
            case SESSIONS_CHATS -> category == CleanupCategory.SESSIONS
                    || category == CleanupCategory.CHATS;
            case PROJECTS -> category == CleanupCategory.PROJECTS;
            case REPOSITORIES -> category == CleanupCategory.REPOSITORY_REGISTRATIONS;
            case EVO_MODELS -> category == CleanupCategory.EVO_MODEL_REGISTRATIONS
                    || category == CleanupCategory.EVO_MODEL_ARTIFACTS;
        };
    }

    /** Parses a scope name; blank means GLOBAL, unknown values are rejected. */
    public static CleanupScope parse(String value) {
        if (value == null || value.isBlank()) {
            return GLOBAL;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        if ("SESSIONS".equals(normalized) || "CHATS".equals(normalized)) {
            return SESSIONS_CHATS;
        }
        if ("REPOSITORY".equals(normalized) || "REPOSITORY_REGISTRATIONS".equals(normalized)) {
            return REPOSITORIES;
        }
        if ("EVO_MODEL".equals(normalized) || "MODELS".equals(normalized)) {
            return EVO_MODELS;
        }
        for (CleanupScope scope : values()) {
            if (scope.name().equals(normalized)) {
                return scope;
            }
        }
        throw new IllegalArgumentException("Unknown CLEAN scope: " + value);
    }
}
