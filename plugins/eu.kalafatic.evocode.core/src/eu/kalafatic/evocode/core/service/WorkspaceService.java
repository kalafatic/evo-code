package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;

import java.util.List;
import java.util.Optional;

/**
 * Workspace application service contract.
 *
 * <p>The single authority for workspace and repository registry state. Repository worktree
 * operations (clone/status/diff/commit) are performed by the repository engine in the
 * repositories bundle; this service owns registry metadata and access policy enforcement
 * decisions.</p>
 */
public interface WorkspaceService {

    Workspace createWorkspace(String name, WorkspaceMode mode, String rootPath);

    Optional<Workspace> getWorkspace(String workspaceId);

    List<Workspace> listWorkspaces();

    /**
     * Adds a repository to a workspace.
     *
     * @throws IllegalArgumentException when a repository with the same name already exists
     */
    Workspace addRepository(String workspaceId, RepositoryRef repository);

    Workspace removeRepository(String workspaceId, String repositoryId);

    List<RepositoryRef> listRepositories(String workspaceId);

    /**
     * Sets or repairs the server-side root folder of a workspace. Implementations that
     * do not support mutation keep the historical behavior.
     */
    default Workspace setRootPath(String workspaceId, String rootPath) {
        throw new UnsupportedOperationException(
                "Workspace root update is not supported by this implementation");
    }

    /** Renames a workspace. */
    default Workspace renameWorkspace(String workspaceId, String name) {
        throw new UnsupportedOperationException(
                "Workspace rename is not supported by this implementation");
    }

    /**
     * Removes a workspace registry entry together with its repositories and session
     * history. Files on disk are never deleted by this operation.
     */
    default void deleteWorkspace(String workspaceId) {
        throw new UnsupportedOperationException(
                "Workspace deletion is not supported by this implementation");
    }
}
