package eu.kalafatic.evocode.harness.eto;

import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;

/** Executes one planned verification item and returns honest status/evidence. */
public interface EtoVerificationRunner {

    record VerificationResult(String status, boolean passed, String evidence) { }

    VerificationResult run(EtoWorkflow workflow, EtoTask task, EtoTestPlanItem test,
                           String workspaceRoot);
}
