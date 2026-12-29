package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.ExecutionState;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.ShellTool;
import eu.kalafatic.evocode.harness.tools.TestTool;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Read-only verification roles (TESTER/REVIEWER/ARCHITECT) must be able to run builds and
 * tests while remaining unable to modify source files or tests.
 */
class ReadOnlyVerificationToolTest {

    @TempDir
    Path temp;

    @Test
    void readOnlyRoleCanRunMavenTestsButCannotModifySources() throws Exception {
        Path root = temp.resolve("ws");
        Path repoDir = root.resolve("project");
        Files.createDirectories(repoDir.resolve("src/main/java/demo"));
        Files.writeString(repoDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>demo</groupId>
                  <artifactId>demo</artifactId>
                  <version>1.0.0</version>
                  <properties>
                    <maven.compiler.release>25</maven.compiler.release>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                  </properties>
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-compiler-plugin</artifactId>
                        <version>3.11.0</version>
                      </plugin>
                      <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-surefire-plugin</artifactId>
                        <version>3.2.5</version>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """);
        Files.writeString(repoDir.resolve("src/main/java/demo/A.java"),
                "package demo; public class A { public static int one() { return 1; } }\n");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        git.commit(repoDir, "seed", "T", "t@example.org");
        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        Workspace workspace = new Workspace("w1", "ws", WorkspaceMode.LOCAL, root.toString(),
                List.of(new RepositoryRef("r1", "repo", repoDir.toString(), null, "master",
                        RepositoryAccessPolicy.READ_WRITE, Instant.now())), Instant.now());
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new TestTool());
        registry.register(new ShellTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        Session session = Session.builder().id("s-ro").workspaceId("w1").title("t")
                .state(SessionState.RUNNING).build();
        ToolContext readOnly = new ToolContext(session, workspace, root, ops, null,
                () -> false, null, null, "run-tester", true);

        var result = toolEngine.execute(readOnly, "run_tests", Map.of("repository", "repo"));
        assertEquals(ExecutionState.COMPLETED, result.state(),
                result.errorMessage() + " / " + result.resultJson());
        assertTrue(result.resultJson().contains("Tests PASSED"), result.resultJson());
        assertTrue(Files.isDirectory(repoDir.resolve("target/classes")),
                "build output directory must be writable for verification roles");

        String source = Files.readString(repoDir.resolve("src/main/java/demo/A.java"));
        var tamper = toolEngine.execute(readOnly, "shell",
                Map.of("repository", "repo",
                        "command", "echo 'HACKED' > project/src/main/java/demo/A.java"));
        assertFalse(tamper.state() == ExecutionState.COMPLETED,
                "read-only role must not modify source files");
        assertEquals(source, Files.readString(repoDir.resolve("src/main/java/demo/A.java")));
    }
}
