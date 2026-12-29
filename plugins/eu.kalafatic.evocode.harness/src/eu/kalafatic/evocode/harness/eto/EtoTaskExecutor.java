package eu.kalafatic.evocode.harness.eto;

import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;

import java.util.List;

/** Contract for executing one ETO implementation task through the existing EVO-Code runtime. */
public interface EtoTaskExecutor {

    record ExecutionResult(boolean success, String evidence, String error, String sessionId) {
        public static ExecutionResult ok(String evidence, String sessionId) {
            return new ExecutionResult(true, evidence == null ? "" : evidence, "", sessionId);
        }

        public static ExecutionResult failed(String error) {
            return new ExecutionResult(false, "", error == null ? "task failed" : error, "");
        }
    }

    ExecutionResult execute(EtoWorkflow workflow, EtoTask task, List<EtoTask> plan);
}
