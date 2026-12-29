package eu.kalafatic.evocode.tests.javatoo;

import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.java.tooling.jdt.JavaWorkspaceManager;
import eu.kalafatic.evocode.java.tooling.tools.JavaDiagnosticsTool;
import eu.kalafatic.evocode.java.tooling.tools.JavaProjectStructureTool;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Read-only Java analysis must not create Eclipse/JDT metadata inside repositories:
 * no .classpath, .settings/, .project or bin/ directories may appear. Project metadata
 * stays inside the Eclipse workspace; repository sources are linked read-only.
 */
class JavaWorkspaceMetadataIsolationTest {

    @Test
    void analysisDoesNotWriteWorkspaceMetadataIntoRepositories() throws Exception {
        JavaToolingFixtures fixtures = new JavaToolingFixtures();
        Path mavenRepo = fixtures.root.resolve("javarepo");
        Path osgiRepo = fixtures.root.resolve("osgirepo");
        Path eclipseRepo = fixtures.root.resolve("eclipserepo");
        String eclipseProjectBefore = Files.readString(
                eclipseRepo.resolve("sample/.project"));
        String eclipseClasspathBefore = Files.readString(
                eclipseRepo.resolve("sample/.classpath"));

        var structure = new JavaProjectStructureTool(fixtures.workspaceManager);
        assertTrue(structure.execute(fixtures.context,
                Map.of("repository", "javarepo")).success());
        assertTrue(structure.execute(fixtures.context,
                Map.of("repository", "osgirepo")).success());
        assertTrue(structure.execute(fixtures.context,
                Map.of("repository", "eclipserepo")).success());
        var diagnostics = new JavaDiagnosticsTool(fixtures.workspaceManager);
        assertTrue(diagnostics.execute(fixtures.context,
                Map.of("repository", "javarepo", "module", "core")).success());

        assertNoMetadata(mavenRepo);
        assertNoMetadata(osgiRepo);
        assertFalse(Files.exists(eclipseRepo.resolve("sample/.settings")),
                ".settings must not be created in the Eclipse fixture project");
        assertFalse(Files.exists(eclipseRepo.resolve("sample/bin")),
                "bin/ must not be created in the Eclipse fixture project");
        assertEquals(eclipseProjectBefore,
                Files.readString(eclipseRepo.resolve("sample/.project")),
                "existing repository .project must remain untouched");
        assertEquals(eclipseClasspathBefore,
                Files.readString(eclipseRepo.resolve("sample/.classpath")),
                "existing repository .classpath must remain untouched");
    }

    @Test
    void tychoLayoutWithPomAndSrcDirectoryIsDiscoveredWithoutRepositoryMetadata()
            throws Exception {
        Path root = Files.createTempDirectory("evo-code-tycho-layout-");
        Path module = root.resolve("eu.example.tokenizer");
        Files.createDirectories(module.resolve("src/eu/example/tokenizer"));
        Files.writeString(module.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion>"
                        + "<groupId>eu.example</groupId><artifactId>tokenizer</artifactId>"
                        + "<version>1.0.0</version></project>");
        Files.writeString(module.resolve("src/eu/example/tokenizer/Tokenizer.java"),
                "package eu.example.tokenizer; public interface Tokenizer {}");
        Workspace workspace = new Workspace("w-tycho", "tycho", WorkspaceMode.LOCAL,
                root.toString(), List.of(), Instant.now());
        RepositoryRef repo = new RepositoryRef("repo", "eu.example.tokenizer",
                module.toString(), null, "master", RepositoryAccessPolicy.READ_ONLY,
                Instant.now());
        JavaWorkspaceManager manager = new JavaWorkspaceManager();
        var handles = manager.scanRepository(workspace, repo);
        assertEquals(1, handles.size(), handles.toString());
        var sources = manager.sourceDirectories(handles.get(0));
        assertTrue(sources.stream().anyMatch(path -> path.endsWith("src")),
                "src/ must be resolved as a source directory: " + sources);
        assertNoMetadata(module);
    }

    private static void assertNoMetadata(Path repository) throws Exception {
        try (var stream = Files.walk(repository)) {
            var created = stream.filter(Files::isDirectory)
                    .filter(path -> Set.of(".settings", "bin").contains(
                            path.getFileName().toString()))
                    .toList();
            assertTrue(created.isEmpty(), "metadata directories created: " + created);
        }
        try (var stream = Files.walk(repository)) {
            var files = stream.filter(Files::isRegularFile)
                    .filter(path -> Set.of(".classpath", ".project").contains(
                            path.getFileName().toString()))
                    .toList();
            assertTrue(files.isEmpty(), "metadata files created: " + files);
        }
    }
}
