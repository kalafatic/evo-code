package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.harness.process.ExecutionService;
import eu.kalafatic.evocode.harness.process.ProcessSandbox;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the process-execution authority: output capture, exit codes, timeouts,
 * cancellation and independence between concurrent executions.
 */
class ExecutionServiceTest {

    @Test
    void runsCommandAndCapturesOutput() throws Exception {
        ExecutionService service = new ExecutionService();
        var ex = service.start(spec("echo hello; echo world", 30, "s1"));
        var result = ex.await();
        assertTrue(result.ok(), "exit=" + result.exitCode());
        assertTrue(ex.output().contains("hello"));
        assertTrue(ex.output().contains("world"));
        assertTrue(ex.outputLength() > 0);
    }

    @Test
    void reportsNonZeroExit() throws Exception {
        ExecutionService service = new ExecutionService();
        var ex = service.start(spec("echo boom; exit 7", 30, "s1"));
        var result = ex.await();
        assertFalse(result.ok());
        assertEquals(7, result.exitCode());
        assertTrue(ex.output().contains("boom"));
    }

    @Test
    void timeoutTerminatesProcess() throws Exception {
        ExecutionService service = new ExecutionService();
        var ex = service.start(spec("sleep 60", 1, "s1"));
        var result = ex.await();
        assertTrue(result.timedOut());
        assertFalse(ex.isAlive());
    }

    @Test
    void cancellationStopsProcess() throws Exception {
        ExecutionService service = new ExecutionService();
        AtomicBoolean cancel = new AtomicBoolean(false);
        var ex = service.start(new ExecutionService.ExecutionSpec(
                List.of("/bin/bash", "-c", "sleep 60"),
                Path.of(System.getProperty("java.io.tmpdir")), Map.of(),
                60, "s1", null, null, "test", cancel::get));
        Thread canceller = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            cancel.set(true);
        });
        canceller.start();
        var result = ex.await();
        canceller.join();
        assertTrue(result.cancelled());
        assertFalse(ex.isAlive());
    }

    @Test
    void concurrentExecutionsAreIndependent() throws Exception {
        ExecutionService service = new ExecutionService();
        var a = service.start(spec("echo A", 30, "s1"));
        var b = service.start(spec("echo B", 30, "s2"));
        var ra = a.await();
        var rb = b.await();
        assertTrue(ra.ok());
        assertTrue(rb.ok());
        assertTrue(a.output().contains("A"));
        assertTrue(b.output().contains("B"));
    }

    @Test
    void outputFromCursorReturnsNewTextOnly() throws Exception {
        ExecutionService service = new ExecutionService();
        var ex = service.start(spec("echo first; sleep 1; echo second", 30, "s1"));
        long cursor = 0;
        while (ex.isAlive()) {
            Thread.sleep(50);
        }
        ex.await();
        String tail = ex.outputFrom(cursor);
        assertTrue(tail.contains("first"));
        assertTrue(tail.contains("second"));
    }

    @Test
    void sanitizesKnownAndPatternSecretEnvironmentKeys() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("OPENAI_API_KEY", "a");
        env.put("DEEPSEEK_API_KEY", "b");
        env.put("MY_CUSTOM_API_KEY", "c");
        env.put("BENCH_UNKNOWN_SECRET", "d");
        env.put("SERVICE_PASSWORD", "e");
        env.put("ACCESS_TOKEN", "f");
        env.put("PATH", "/usr/bin");
        env.put("HOME", "/tmp/home");
        env.put("PWD", "/tmp");
        env.put("TMPDIR", "/tmp");
        ExecutionService.sanitizeEnvironment(env);
        assertEquals(Map.of("PATH", "/usr/bin", "HOME", "/tmp/home", "PWD", "/tmp",
                "TMPDIR", "/tmp"), env);
        assertTrue(ExecutionService.isSecretEnvironmentKey("DEEPSEEK_API_KEY"));
        assertTrue(ExecutionService.isSecretEnvironmentKey("BENCH_UNKNOWN_SECRET"));
        assertFalse(ExecutionService.isSecretEnvironmentKey("PATH"));
        assertFalse(ExecutionService.isSecretEnvironmentKey("JAVA_HOME"));
    }

    @Test
    void osSandboxConfinesFilesystemAndNetwork() throws Exception {
        Assumptions.assumeTrue(ProcessSandbox.available(),
                "Landlock ABI >= 4 is required for this OS sandbox regression test");
        Path root = Files.createTempDirectory("evo-code-sandbox-test-");
        Path workspace = Files.createDirectory(root.resolve("ws"));
        Files.writeString(root.resolve("outside-secret.txt"), "OUTSIDE_SECRET\n");
        ExecutionService service = new ExecutionService();
        String script = String.join("; ",
                "printf inside > inside.txt",
                "printf tmp > \"$TMPDIR/private.txt\"",
                "if cat ../outside-secret.txt 2>/dev/null; then echo OUTSIDE_LEAK; else echo OUTSIDE_BLOCKED; fi",
                "if (echo escaped > ../escaped.txt) 2>/dev/null; then echo WRITE_LEAK; else echo WRITE_BLOCKED; fi",
                "if (echo x > /dev/tcp/127.0.0.1/11434) 2>/dev/null; then echo NET_LEAK; else echo NET_BLOCKED; fi",
                "echo SANDBOX_DONE");
        var ex = service.start(new ExecutionService.ExecutionSpec(
                List.of("/bin/bash", "-c", script), workspace, Map.of(), 30,
                "s-sandbox", null, null, "sandbox-test", null, workspace));
        var result = ex.await();
        String output = ex.output();
        assertTrue(ex.sandboxed(), "execution must report OS sandbox active");
        assertTrue(result.ok(), "exit=" + result.exitCode() + " output=" + output);
        assertTrue(output.contains("OUTSIDE_BLOCKED"), output);
        assertTrue(output.contains("WRITE_BLOCKED"), output);
        assertTrue(output.contains("NET_BLOCKED"), output);
        assertFalse(output.contains("OUTSIDE_LEAK"), output);
        assertFalse(output.contains("WRITE_LEAK"), output);
        assertFalse(output.contains("NET_LEAK"), output);
        assertTrue(Files.exists(workspace.resolve("inside.txt")));
        assertFalse(Files.exists(root.resolve("escaped.txt")));
    }

    @Test
    void timeoutTerminatesActualProcessTree() throws Exception {
        Path root = Files.createTempDirectory("evo-code-timeout-tree-");
        Path workspace = Files.createDirectory(root.resolve("ws"));
        ExecutionService service = new ExecutionService();
        String script = "sleep 60 & echo $! > child.pid; wait";
        var ex = service.start(new ExecutionService.ExecutionSpec(
                List.of("/bin/bash", "-c", script), workspace, Map.of(), 1,
                "s-tree", null, null, "timeout-tree", null, workspace));
        var result = ex.await();
        assertTrue(result.timedOut(), "execution must time out");
        Thread.sleep(300);
        String pidText = Files.exists(workspace.resolve("child.pid"))
                ? Files.readString(workspace.resolve("child.pid")).strip() : "";
        assertFalse(pidText.isBlank(), "child pid record expected");
        long pid = Long.parseLong(pidText);
        boolean alive = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        assertFalse(alive, "timeout must terminate descendant process " + pid);
        assertFalse(ex.isAlive());
    }

    @Test
    void readOnlyWorkspaceIsEnforcedByOsSandbox() throws Exception {
        Assumptions.assumeTrue(ProcessSandbox.available(),
                "Landlock ABI >= 4 is required for OS read-only workspace isolation");
        Path root = Files.createTempDirectory("evo-code-readonly-sandbox-");
        Path workspace = Files.createDirectory(root.resolve("ws"));
        Files.writeString(workspace.resolve("existing.txt"), "ORIGINAL\n");
        ExecutionService service = new ExecutionService();
        String script = String.join("; ",
                "cat existing.txt",
                "if (echo changed > existing.txt) 2>/dev/null; then echo WRITE_LEAK; else echo WRITE_BLOCKED; fi",
                "if (echo new > new.txt) 2>/dev/null; then echo CREATE_LEAK; else echo CREATE_BLOCKED; fi",
                "echo DONE");
        var ex = service.start(new ExecutionService.ExecutionSpec(
                List.of("/bin/bash", "-c", script), workspace, Map.of(), 30,
                "s-readonly", null, null, "readonly-test", null, workspace, true));
        var result = ex.await();
        String output = ex.output();
        assertTrue(ex.sandboxed(), "read-only execution must run under OS isolation");
        assertTrue(result.ok(), "exit=" + result.exitCode() + " output=" + output);
        assertTrue(output.contains("ORIGINAL"), output);
        assertTrue(output.contains("WRITE_BLOCKED"), output);
        assertTrue(output.contains("CREATE_BLOCKED"), output);
        assertFalse(output.contains("WRITE_LEAK"), output);
        assertFalse(output.contains("CREATE_LEAK"), output);
        assertEquals("ORIGINAL\n", Files.readString(workspace.resolve("existing.txt")));
        assertFalse(Files.exists(workspace.resolve("new.txt")));
    }

    private ExecutionService.ExecutionSpec spec(String command, long timeout, String session) {
        return new ExecutionService.ExecutionSpec(
                List.of("/bin/bash", "-c", command),
                Path.of(System.getProperty("java.io.tmpdir")), Map.of(),
                timeout, session, null, null, "test", null);
    }
}
