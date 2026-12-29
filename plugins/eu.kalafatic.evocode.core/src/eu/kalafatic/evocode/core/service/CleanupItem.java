package eu.kalafatic.evocode.core.service;

/**
 * One discovered cleanup object.
 *
 * @param category       preview category
 * @param subCategory    settings/store sub-category (for example agents/profiles/backups)
 * @param id             stable object identifier (never secret content)
 * @param location       storage location (table or file path)
 * @param sizeBytes      artifact size when known, otherwise 0
 * @param updatedAtMillis authoritative updatedAt in epoch millis, 0 when missing/invalid
 * @param action         planned disposition
 * @param reason         explanation for retain/block/exclude/delete
 */
public record CleanupItem(
        CleanupCategory category,
        String subCategory,
        String id,
        String location,
        long sizeBytes,
        long updatedAtMillis,
        CleanupAction action,
        String reason) {
}
