package eu.kalafatic.evocode.harness.eto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.harness.tool.ToolRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Evidence-based repository, environment, tool and capability discovery. */
public final class EtoDiscoveryEngine {

    private static final int MAX_FILES = 4000;
    private final Supplier<WorkspaceService> workspaceSupplier;
    private final Supplier<ToolRegistry> toolRegistry;
    private final EtoResourceManager resources;
    private final ObjectMapper mapper = new ObjectMapper();

    public EtoDiscoveryEngine(Supplier<WorkspaceService> workspaceSupplier,
                              Supplier<ToolRegistry> toolRegistry,
                              EtoResourceManager resources) {
        this.workspaceSupplier = workspaceSupplier == null ? () -> null : workspaceSupplier;
        this.toolRegistry = toolRegistry == null ? () -> null : toolRegistry;
        this.resources = resources;
    }

    public String discover(String workflowId, String workspaceId, String assignment) {
        ObjectNode root = mapper.createObjectNode();
        root.put("workflowId", workflowId);
        root.put("workspaceId", workspaceId == null ? "" : workspaceId);
        ArrayNode evidence = root.putArray("evidence");
        ArrayNode existingCapabilities = root.putArray("existingCapabilities");
        ArrayNode missingCapabilities = root.putArray("missingCapabilities");
        ArrayNode risks = root.putArray("risks");
        ArrayNode dependencies = root.putArray("dependencies");
        ArrayNode sourceLocations = root.putArray("sourceLocations");
        Set<String> modules = new LinkedHashSet<>();
        Set<String> buildFiles = new LinkedHashSet<>();
        Set<String> docs = new LinkedHashSet<>();
        Set<String> testFiles = new LinkedHashSet<>();
        Set<String> matchingFiles = new LinkedHashSet<>();
        List<String> todos = new ArrayList<>();
        int javaFiles = 0;
        int totalFiles = 0;
        Path rootPath = null;
        String repositoryName = "";
        WorkspaceService workspaces = workspaceSupplier.get();
        Workspace workspace = null;
        if (workspaces != null && workspaceId != null && !workspaceId.isBlank()) {
            workspace = workspaces.getWorkspace(workspaceId).orElse(null);
        }
        if (workspace != null) {
            root.put("workspaceName", workspace.name());
            if (workspace.rootPath() != null && !workspace.rootPath().isBlank()) {
                rootPath = Path.of(workspace.rootPath());
            }
            ArrayNode repoNodes = root.putArray("repositories");
            for (RepositoryRef repo : workspace.repositories()) {
                ObjectNode rn = repoNodes.addObject();
                rn.put("id", repo.id());
                rn.put("name", repo.name());
                rn.put("localPath", repo.localPath());
                rn.put("branch", repo.branch());
                rn.put("accessPolicy", repo.accessPolicy().name());
                if (repositoryName.isBlank()) repositoryName = repo.name();
                try {
                    Path rp = Path.of(repo.localPath());
                    if (!repo.localPath().isBlank() && Files.isDirectory(rp)) {
                        if (rootPath == null) rootPath = rp;
                        evidence.add("repository path exists: " + repo.name() + " at " + rp);
                    }
                } catch (Exception ignored) {
                }
            }
            if (!workspace.repositories().isEmpty()) {
                dependencies.add("workspace repositories: " + workspace.repositories().size());
                evidence.add("workspace registry: " + workspace.name() + " with "
                        + workspace.repositories().size() + " repository(ies)");
            } else {
                risks.add("workspace has no registered repositories; using workspace root");
                evidence.add("workspace registry: " + workspace.name() + " has 0 repositories");
            }
            if (rootPath != null && !Files.isDirectory(rootPath)
                    && workspace.repositories().stream().findFirst().isPresent()) {
                try {
                    Path rp = Path.of(workspace.repositories().get(0).localPath());
                    if (Files.isDirectory(rp)) rootPath = rp;
                } catch (Exception ignored) {
                }
            }
        } else if (workspaceId != null && !workspaceId.isBlank()) {
            risks.add("workspace id not found: " + workspaceId);
            evidence.add("workspace lookup failed for id=" + workspaceId);
        }
        root.put("repository", repositoryName);
        if (rootPath != null && Files.isDirectory(rootPath)) {
            Path base = rootPath;
            root.put("rootPath", base.toString());
            List<Path> files = new ArrayList<>();
            try {
                Files.walkFileTree(base, new java.nio.file.SimpleFileVisitor<>() {
                    @Override
                    public java.nio.file.FileVisitResult preVisitDirectory(Path dir,
                            BasicFileAttributes attrs) {
                        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                        if (dir.equals(base)) return java.nio.file.FileVisitResult.CONTINUE;
                        if (List.of(".git", "target", "build", "node_modules", "bin", "out",
                                ".settings", ".mvn", ".idea", "dist").contains(name)) {
                            return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                        }
                        if (dir.getParent() != null && dir.getParent().equals(base)
                                && !name.equals("src") && !name.startsWith(".")) {
                            modules.add(name);
                        }
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }

                    @Override
                    public java.nio.file.FileVisitResult visitFile(Path file,
                            BasicFileAttributes attrs) {
                        if (files.size() < MAX_FILES) files.add(file);
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                risks.add("repository walk failed: " + e.getMessage());
            }
            List<String> assignmentWords = keywords(assignment);
            for (Path file : files) {
                if (!Files.isRegularFile(file)) continue;
                totalFiles++;
                String name = file.getFileName().toString();
                String relative = base.relativize(file).toString().replace('\\', '/');
                if (name.endsWith(".java")) {
                    javaFiles++;
                    if (relative.contains("/src/test/") || name.endsWith("Test.java")) {
                        testFiles.add(relative);
                    }
                    String lowerName = name.toLowerCase(Locale.ROOT);
                    for (String w : assignmentWords) {
                        if (lowerName.contains(w)) {
                            matchingFiles.add(relative);
                            break;
                        }
                    }
                }
                if (List.of("pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
                        "build.sh", "run-tests.sh", "mvnw", "gradlew", "Makefile",
                        "package.json", "CMakeLists.txt").contains(name)) {
                    buildFiles.add(relative);
                }
                if (name.equalsIgnoreCase("README.md") || name.equalsIgnoreCase("README")
                        || name.toLowerCase(Locale.ROOT).endsWith(".md")) {
                    docs.add(relative);
                }
                long size = 0;
                try { size = Files.size(file); } catch (Exception ignored) {}
                if (size > 0 && size < 256 * 1024 && (name.endsWith(".java")
                        || name.endsWith(".md") || name.endsWith(".xml")
                        || name.endsWith(".js") || name.endsWith(".py")
                        || name.endsWith(".sh")) && todos.size() < 40) {
                    try {
                        String content = Files.readString(file);
                        for (String line : content.split("\\R")) {
                            if (line.contains("TODO") || line.contains("FIXME")
                                    || line.contains("PARTIAL")) {
                                todos.add(relative + ": " + line.trim());
                                if (todos.size() >= 40) break;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            root.put("totalFilesScanned", totalFiles);
            root.put("javaFiles", javaFiles);
            root.put("fileScanBounded", files.size() >= MAX_FILES);
            ArrayNode mods = root.putArray("modules");
            modules.stream().sorted().forEach(mods::add);
            ArrayNode builds = root.putArray("buildFiles");
            buildFiles.stream().sorted().forEach(builds::add);
            ArrayNode docsNode = root.putArray("documentation");
            docs.stream().sorted().limit(30).forEach(docsNode::add);
            ArrayNode tests = root.putArray("tests");
            testFiles.stream().sorted().limit(60).forEach(tests::add);
            ArrayNode samples = root.putArray("matchingSources");
            matchingFiles.stream().sorted().limit(40).forEach(samples::add);
            ArrayNode todoNode = root.putArray("todos");
            todos.forEach(todoNode::add);
            if (!matchingFiles.isEmpty()) {
                existingCapabilities.add("existing source files matching assignment terms: "
                        + matchingFiles.size());
                matchingFiles.stream().sorted().limit(10).forEach(sourceLocations::add);
            }
            if (!testFiles.isEmpty()) {
                existingCapabilities.add("existing tests: " + testFiles.size());
            } else {
                missingCapabilities.add("no existing automated tests discovered");
            }
            if (!buildFiles.isEmpty()) {
                existingCapabilities.add("build configuration: " + String.join(", ",
                        buildFiles.stream().sorted().toList()));
            } else {
                missingCapabilities.add("no standard build configuration discovered");
                risks.add("build/test command may need explicit specification");
            }
            evidence.add("repository scan: " + totalFiles + " files (" + javaFiles
                    + " Java), " + modules.size() + " top-level modules, "
                    + testFiles.size() + " test files");
            // Test/build command detection.
            String buildCommand = buildCommand(base, buildFiles);
            String testCommand = testCommand(base, buildFiles);
            root.put("buildCommand", buildCommand);
            root.put("testCommand", testCommand);
            if (!buildCommand.isBlank()) evidence.add("detected build command: " + buildCommand);
            if (!testCommand.isBlank()) evidence.add("detected test command: " + testCommand);
            else missingCapabilities.add("no automated test command detected");
        } else {
            root.put("rootPath", "");
            risks.add("workspace root directory is unavailable; discovery limited to environment");
            evidence.add("repository filesystem discovery skipped (no existing root directory)");
        }
        // Environment and tools.
        EtoResourceManager.Snapshot snapshot = resources.discover();
        ObjectNode env = root.putObject("environment");
        env.put("osName", snapshot.osName());
        env.put("osVersion", snapshot.osVersion());
        env.put("javaVersion", snapshot.javaVersion());
        env.put("cpuCores", snapshot.cpuCores());
        env.put("ramTotalMb", snapshot.ramTotalMb());
        env.put("ramFreeMb", snapshot.ramFreeMb());
        env.put("diskTotalMb", snapshot.diskTotalMb());
        env.put("diskFreeMb", snapshot.diskFreeMb());
        env.put("gpuAvailable", !snapshot.gpus().isEmpty());
        ArrayNode gpus = env.putArray("gpus");
        for (EtoResourceManager.GpuDevice gpu : snapshot.gpus()) {
            ObjectNode gn = gpus.addObject();
            gn.put("index", gpu.index());
            gn.put("name", gpu.name());
            gn.put("totalMb", gpu.totalMb());
            gn.put("freeMb", gpu.freeMb());
            gn.put("usedMb", gpu.usedMb());
            gn.put("utilizationPercent", gpu.utilizationPercent());
        }
        ArrayNode toolNode = root.putArray("tools");
        ToolRegistry registry = toolRegistry.get();
        Set<String> toolNames = new LinkedHashSet<>();
        if (registry != null) {
            registry.definitions().stream().sorted(Comparator.comparing(d -> d.name()))
                    .forEach(d -> toolNames.add(d.name()));
        }
        for (String t : toolNames) toolNode.add(t);
        ObjectNode execNode = root.putObject("executables");
        snapshot.executables().forEach(execNode::put);
        ArrayNode skills = root.putArray("skills");
        skills.add("repository-analysis");
        skills.add("java-25");
        if (!snapshot.gpus().isEmpty()) skills.add("gpu-inference");
        root.put("recommendedImplementationBoundary",
                "Extend existing EVO-Code modules and services; reuse ToolEngine, SessionExecutor, "
                        + "RuntimeManager and SQLite persistence; do not add a second runtime.");
        evidence.add("environment measured: " + snapshot.cpuCores() + " CPU cores, "
                + snapshot.ramFreeMb() + "/" + snapshot.ramTotalMb() + " MB RAM, "
                + snapshot.diskFreeMb() + " MB disk free, " + snapshot.gpus().size() + " GPU(s)");
        evidence.add("available tools: " + toolNames.size() + " registered");
        if (snapshot.gpus().isEmpty()) {
            risks.add("no GPU detected by resource discovery");
        }
        return root.toString();
    }

    private List<String> keywords(String assignment) {
        Set<String> words = new LinkedHashSet<>();
        if (assignment != null) {
            for (String raw : assignment.toLowerCase(Locale.ROOT).split("\\W+")) {
                if (raw.length() >= 5 && !Set.of("implement", "should", "must", "system",
                        "existing", "provide", "support", "required", "requirements",
                        "workflow", "execution").contains(raw)) {
                    words.add(raw);
                }
            }
        }
        return List.copyOf(words);
    }

    private String buildCommand(Path base, Set<String> buildFiles) {
        if (buildFiles.contains("build.sh")) return "./build.sh";
        if (buildFiles.contains("mvnw")) return "./mvnw -B compile";
        if (buildFiles.contains("pom.xml")) return "mvn -B compile";
        if (buildFiles.contains("gradlew")) return "./gradlew compileJava";
        if (buildFiles.contains("Makefile")) return "make";
        return "";
    }

    private String testCommand(Path base, Set<String> buildFiles) {
        if (buildFiles.contains("run-tests.sh")) return "./run-tests.sh";
        if (buildFiles.contains("mvnw")) return "./mvnw -B test";
        if (buildFiles.contains("pom.xml")) return "mvn -B test";
        if (buildFiles.contains("gradlew")) return "./gradlew test";
        if (buildFiles.contains("build.sh") && buildFiles.contains("run-tests.sh")) {
            return "./run-tests.sh";
        }
        return "";
    }
}
