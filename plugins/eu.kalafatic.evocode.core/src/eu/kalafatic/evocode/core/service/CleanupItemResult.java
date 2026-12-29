package eu.kalafatic.evocode.core.service;

/** Result of acting on one planned cleanup item. */
public record CleanupItemResult(
        CleanupCategory category,
        String subCategory,
        String id,
        String location,
        CleanupAction action,
        String result,
        String failureReason) {
}
