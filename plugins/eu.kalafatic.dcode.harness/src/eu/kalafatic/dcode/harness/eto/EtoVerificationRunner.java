package eu.kalafatic.dcode.harness.eto;

import eu.kalafatic.dcode.core.eto.EtoTask;
import eu.kalafatic.dcode.core.eto.EtoTestPlanItem;
import eu.kalafatic.dcode.core.eto.EtoWorkflow;

/** Executes one planned verification item and returns honest status/evidence. */
public interface EtoVerificationRunner {

    record VerificationResult(String status, boolean passed, String evidence) { }

    VerificationResult run(EtoWorkflow workflow, EtoTask task, EtoTestPlanItem test,
                           String workspaceRoot);
}
