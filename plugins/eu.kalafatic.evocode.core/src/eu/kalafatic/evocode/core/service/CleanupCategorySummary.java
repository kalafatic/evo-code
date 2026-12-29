package eu.kalafatic.evocode.core.service;

import java.util.List;

/** Aggregated preview row for one cleanup category. */
public record CleanupCategorySummary(
        CleanupCategory category,
        int found,
        int retained,
        int toDelete,
        int blocked,
        int excluded,
        List<CleanupItem> items) {

    public CleanupCategorySummary {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static CleanupCategorySummary from(CleanupCategory category, List<CleanupItem> items) {
        List<CleanupItem> safe = items == null ? List.of() : List.copyOf(items);
        int retained = 0;
        int toDelete = 0;
        int blocked = 0;
        int excluded = 0;
        for (CleanupItem item : safe) {
            switch (item.action()) {
                case RETAIN -> retained++;
                case DELETE -> toDelete++;
                case BLOCK -> blocked++;
                case EXCLUDE -> excluded++;
            }
        }
        return new CleanupCategorySummary(category, safe.size(), retained, toDelete,
                blocked, excluded, safe);
    }

    public static CleanupCategorySummary empty(CleanupCategory category) {
        return new CleanupCategorySummary(category, 0, 0, 0, 0, 0, List.of());
    }
}
