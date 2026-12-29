package eu.kalafatic.evocode.core.service;

import java.util.List;
import java.util.Optional;

/**
 * Unified CLEAN contract shared by the EVO-Code API, RCP UI and Web UI.
 *
 * <p>Retention: the 10 most recently updated entries per applicable settings category
 * are retained; missing/invalid updatedAt falls back to createdAt when valid, otherwise
 * epoch 0; timestamp ties are broken by stable identifier ascending. Sessions, chats,
 * project/repository registrations, obsolete EVO model data and application-owned
 * caches are removed. Active/blocked session, workspace, chat, candidate and attachment
 * metadata references are cancelled/removed as part of confirmed CLEAN; only
 * excluded external/user-owned resources, protected settings and actual source/Git
 * working trees are preserved.</p>
 */
public interface CleanupService {

    /** Read-only discovery + plan. Persists a PREVIEW manifest for operationId. */
    CleanupPreview preview(CleanupScope scope);

    /**
     * Executes a previously previewed operation. Requires explicit confirmation and an
     * existing preview manifest. Re-plans live state, verifies the result and writes the
     * final manifest. Repeated execution of a completed manifest is safe/idempotent.
     */
    CleanupExecutionResult execute(String operationId, CleanupScope scope, boolean confirmed);

    /**
     * Executes a previously previewed operation with optional explicit force flag for
     * backward compatibility. Confirmed CLEAN deletes blocked (active/stale) application
     * metadata references as well; it never deletes excluded resources, protected
     * settings or user-owned source/Git working trees. Default implementation rejects
     * force for implementations that do not support it.
     */
    default CleanupExecutionResult execute(String operationId, CleanupScope scope,
            boolean confirmed, boolean force) {
        if (force) {
            throw new IllegalArgumentException("CLEAN force delete is not supported");
        }
        return execute(operationId, scope, confirmed);
    }

    /** Persisted manifests (preview and executed), newest first. */
    List<CleanupManifestSummary> listManifests();

    /** Raw persisted manifest JSON for an operation id. */
    Optional<String> readManifest(String operationId);
}
