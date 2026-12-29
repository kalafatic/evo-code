package eu.kalafatic.evocode.java.tooling.tools;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;
import eu.kalafatic.evocode.java.tooling.jdt.JavaWorkspaceManager;
import eu.kalafatic.evocode.java.tooling.jdt.ToolingException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal Tycho build validation for Eclipse plugin/test-plugin modules. */
public final class PdeValidateTychoTool extends AbstractJavaTool {

    public PdeValidateTychoTool(JavaWorkspaceManager workspaceManager) {
        super(workspaceManager);
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("pde_validate_tycho",
                "Validate a module's pom.xml for Tycho usage: packaging, tycho-maven-plugin "
                        + "and a target-platform reference. Reports concrete issues.",
                "{\"type\":\"object\",\"properties\":{\"repository\":{\"type\":\"string\"},"
                        + "\"module\":{\"type\":\"string\",\"description\":\"module dir relative "
                        + "to the repository, optional\"}},\"required\":[\"repository\"]}",
                true, ToolScope.REPOSITORY);
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        try {
            var repository = repository(context, arg(arguments, "repository"));
            String module = arg(arguments, "module");
            Path dir = module == null || module.isBlank()
                    ? Path.of(repository.localPath())
                    : Path.of(repository.localPath()).resolve(module).normalize();
            Path pom = dir.resolve("pom.xml");
            if (!Files.isRegularFile(pom)) {
                throw new ToolingException("No pom.xml in " + dir);
            }
            String xml = Files.readString(pom, StandardCharsets.UTF_8);
            List<String> issues = new ArrayList<>();
            String packaging = tag(xml, "packaging");
            boolean tycho = xml.contains("org.eclipse.tycho")
                    && xml.contains("tycho-maven-plugin");
            boolean eclipsePackaging = "eclipse-plugin".equals(packaging)
                    || "eclipse-test-plugin".equals(packaging)
                    || "eclipse-feature".equals(packaging)
                    || "eclipse-repository".equals(packaging);
            boolean targetPlatform = xml.contains("<target>")
                    || xml.contains("target-platform-configuration")
                    || xml.contains("<targetPlatform>");
            if (!eclipsePackaging) {
                issues.add("packaging is '" + packaging + "', not an Eclipse/Tycho packaging");
            }
            if (!tycho) {
                issues.add("tycho-maven-plugin is not declared in this pom (it may be in a "
                        + "parent; verify inheritance)");
            }
            if (!targetPlatform) {
                issues.add("no target-platform configuration/reference found in this pom "
                        + "(parent may provide it)");
            }
            ObjectNode root = object();
            root.put("repository", repository.name());
            root.put("module", dir.toString());
            root.put("pom", pom.toString());
            root.put("packaging", packaging);
            root.put("tychoPlugin", tycho);
            root.put("eclipsePackaging", eclipsePackaging);
            root.put("targetPlatformReference", targetPlatform);
            root.put("valid", issues.isEmpty());
            ArrayNode list = root.putArray("issues");
            issues.forEach(list::add);
            return ToolResult.ok(root.toString());
        } catch (ToolingException e) {
            return failure(e);
        } catch (Exception e) {
            return failure(new ToolingException("Tycho validation failed: "
                    + e.getMessage(), e));
        }
    }

    private static String tag(String xml, String name) {
        Matcher matcher = Pattern.compile("<" + name + ">\\s*([^<]+?)\\s*</" + name + ">")
                .matcher(xml);
        return matcher.find() ? matcher.group(1).trim() : "";
    }
}
