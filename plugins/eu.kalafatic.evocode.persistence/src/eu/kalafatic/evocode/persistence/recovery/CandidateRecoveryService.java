package eu.kalafatic.evocode.persistence.recovery;

import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.service.CandidateService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;

/**
 * Restart recovery for evolutionary candidates. A candidate left {@code IMPLEMENTING} (or
 * {@code PROPOSED}) has no runtime executing it after a restart: it is reconciled to
 * {@code INTERRUPTED} so it can be distinguished from completed/rejected candidates and
 * never silently re-run. Terminal candidates (EVALUATED/SELECTED/REJECTED/INTEGRATED) are
 * preserved untouched.
 */
public final class CandidateRecoveryService {

    private final SessionService sessionService;
    private final WorkspaceService workspaceService;
    private final CandidateService candidateService;

    public CandidateRecoveryService(SessionService sessionService,
                                    WorkspaceService workspaceService,
                                    CandidateService candidateService) {
        this.sessionService = sessionService;
        this.workspaceService = workspaceService;
        this.candidateService = candidateService;
    }

    /** Runs the reconciliation pass and returns the number of candidates reconciled. */
    public int recover() {
        int reconciled = 0;
        for (var workspace : workspaceService.listWorkspaces()) {
            for (Session session : sessionService.listSessions(workspace.id())) {
                for (Candidate candidate : candidateService.listBySession(session.getId())) {
                    if (Candidate.IMPLEMENTING.equals(candidate.state())
                            || Candidate.PROPOSED.equals(candidate.state())) {
                        candidateService.update(candidate.id(), Candidate.INTERRUPTED,
                                "interrupted at restart");
                        reconciled++;
                    }
                }
            }
        }
        EvoCodeLog.info("recovery", "Candidate recovery complete (" + reconciled
                + " candidate(s) reconciled)");
        return reconciled;
    }
}
