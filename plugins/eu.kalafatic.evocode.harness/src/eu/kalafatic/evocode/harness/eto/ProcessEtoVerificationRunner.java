package eu.kalafatic.evocode.harness.eto;

import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.harness.process.ExecutionService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Runs ETO verification commands through the existing ExecutionService process authority. */
public final class ProcessEtoVerificationRunner implements EtoVerificationRunner {

    public static final String PASSED = "PASSED";
    public static final String FAILED = "FAILED";
    public static final String NOT_EXECUTED = "NOT_EXECUTED";
    public static final String BLOCKED = "BLOCKED";
    public static final String NOT_VERIFIED = "NOT_VERIFIED";

    private final Supplier<ExecutionService> executions;
    private final long timeoutSeconds;

    public ProcessEtoVerificationRunner(Supplier<ExecutionService> executions,
                                        long timeoutSeconds) {
        this.executions = executions == null ? () -> null : executions;
        this.timeoutSeconds = timeoutSeconds <= 0 ? 300 : timeoutSeconds;
    }

    @Override
    public VerificationResult run(EtoWorkflow workflow, EtoTask task, EtoTestPlanItem test,
                                  String workspaceRoot) {
        if (test == null) return new VerificationResult(NOT_EXECUTED, false, "no test item");
        String command = test.command() == null ? "" : test.command().trim();
        if (command.isBlank()) {
            return new VerificationResult(NOT_VERIFIED, false,
                    "no executable verification command was specified for " + test.id());
        }
        ExecutionService service = executions.get();
        if (service == null) {
            return new VerificationResult(NOT_EXECUTED, false,
                    "existing ExecutionService is unavailable; verification not executed");
        }
        Path cwd = workspaceRoot == null || workspaceRoot.isBlank()
                ? Path.of(System.getProperty("user.dir")) : Path.of(workspaceRoot);
        if (!Files.isDirectory(cwd)) {
            return new VerificationResult(BLOCKED, false,
                    "workspace root does not exist: " + cwd);
        }
        try {
            ExecutionService.Execution execution = service.start(
                    new ExecutionService.ExecutionSpec(
                            List.of("/bin/bash", "-c", command), cwd, Map.of(),
                            timeoutSeconds, "eto-verify", null, null,
                            "eto-verify:" + test.id(), () -> false, cwd, false));
            ExecutionService.AwaitResult result = execution.await();
            String output = execution.output();
            String tail = output.length() > 4000
                    ? output.substring(output.length() - 4000) : output;
            if (result.timedOut()) {
                return new VerificationResult(FAILED, false,
                        "verification timed out after " + timeoutSeconds + "s: " + command
                                + "\n" + tail);
            }
            if (result.cancelled()) {
                return new VerificationResult(FAILED, false,
                        "verification cancelled: " + command + "\n" + tail);
            }
            if (result.exitCode() == 0) {
                return new VerificationResult(PASSED, true,
                        "command `" + command + "` exited 0\n" + tail);
            }
            return new VerificationResult(FAILED, false,
                    "command `" + command + "` exited " + result.exitCode() + "\n" + tail);
        } catch (Exception e) {
            return new VerificationResult(FAILED, false,
                    "verification process could not start: " + e.getMessage());
        }
    }
}
