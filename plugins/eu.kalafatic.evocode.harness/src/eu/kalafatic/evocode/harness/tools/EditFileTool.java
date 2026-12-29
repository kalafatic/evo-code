package eu.kalafatic.evocode.harness.tools;

import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Replaces one text occurrence inside a workspace file (surgical edit). */
public final class EditFileTool implements Tool {

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("edit_file",
                "Replace an exact text block inside a workspace file. Fails when the old "
                        + "text occurs zero or more than once.",
                "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},"
                        + "\"oldText\":{\"type\":\"string\"},\"newText\":{\"type\":\"string\"}},"
                        + "\"required\":[\"path\",\"oldText\",\"newText\"]}",
                false, ToolScope.WORKSPACE);
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        if (context.readOnly()) {
            return ToolResult.failure("edit_file is blocked for read-only agent roles");
        }
        String relative = ToolArgs.string(arguments, "path", null);
        String oldText = ToolArgs.string(arguments, "oldText", null);
        String newText = ToolArgs.string(arguments, "newText", null);
        if (relative == null || oldText == null || newText == null) {
            return ToolResult.failure("Arguments 'path', 'oldText' and 'newText' are required");
        }
        Path file = eu.kalafatic.evocode.harness.tool.ToolEngine.resolveContained(
                context.workspaceRoot(), relative);
        try {
            String content = Files.readString(file);
            int index = content.indexOf(oldText);
            if (index >= 0) {
                if (content.indexOf(oldText, index + oldText.length()) >= 0) {
                    return ToolResult.failure("oldText is ambiguous (occurs more than once) in "
                            + relative);
                }
                String updated = content.substring(0, index) + newText
                        + content.substring(index + oldText.length());
                Files.writeString(file, updated);
                context.log("edit_file: " + relative);
                return ToolResult.ok("Edited " + relative);
            }
            // Aider-style whitespace-tolerant matching (adapted design): models often emit
            // the right lines with slightly different leading indentation. Apply only when
            // the stripped-line block matches exactly once; ambiguous or fuzzy content is
            // rejected with a model-readable diagnostic.
            String matched = flexibleWhitespaceReplace(content, oldText, newText);
            if (matched != null) {
                Files.writeString(file, matched);
                context.log("edit_file: " + relative + " (flexible indentation match)");
                return ToolResult.ok("Edited " + relative
                        + " (matched ignoring leading indentation)");
            }
            return ToolResult.failure("oldText not found in " + relative
                    + ". Provide the exact existing block (including indentation). "
                    + "No file change was made.");
        } catch (IOException e) {
            return ToolResult.failure("Failed to edit file: " + e.getMessage());
        }
    }

    /**
     * Replaces one unique block matching {@code oldText} when only leading indentation
     * differs. The replacement is shifted to the matched block's indentation. Returns null
     * when no unique match exists (ambiguous matches are not applied).
     */
    static String flexibleWhitespaceReplace(String content, String oldText, String newText) {
        if (content == null || oldText == null || newText == null) {
            return null;
        }
        List<String> whole = lines(content);
        List<String> part = lines(oldText);
        List<String> replacement = lines(newText);
        if (part.isEmpty()) {
            return null;
        }
        int match = findUniqueBlock(whole, part);
        if (match < 0) {
            if (part.size() > 2 && part.get(0).isBlank()) {
                List<String> trimmed = new ArrayList<>(part.subList(1, part.size()));
                match = findUniqueBlock(whole, trimmed);
                if (match >= 0) {
                    part = trimmed;
                }
            }
        }
        if (match < 0) {
            return null;
        }
        String indent = leadingWhitespace(whole.get(match));
        List<String> adjusted = new ArrayList<>();
        for (String line : replacement) {
            adjusted.add(line.isBlank() ? line : indent + line.stripLeading());
        }
        List<String> result = new ArrayList<>();
        result.addAll(whole.subList(0, match));
        result.addAll(adjusted);
        result.addAll(whole.subList(match + part.size(), whole.size()));
        return String.join("\n", result);
    }

    private static int findUniqueBlock(List<String> whole, List<String> part) {
        int found = -1;
        for (int i = 0; i + part.size() <= whole.size(); i++) {
            boolean ok = true;
            for (int j = 0; j < part.size(); j++) {
                if (!whole.get(i + j).stripLeading().equals(part.get(j).stripLeading())) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                if (found >= 0) {
                    return -2; // ambiguous: reject
                }
                found = i;
            }
        }
        return found;
    }

    private static List<String> lines(String text) {
        // Preserve internal blank lines, normalize line endings; a trailing newline does
        // not create an extra replacement line.
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.endsWith("\n")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return new ArrayList<>(java.util.Arrays.asList(normalized.split("\n", -1)));
    }

    private static String leadingWhitespace(String line) {
        int i = 0;
        while (i < line.length() && Character.isWhitespace(line.charAt(i))) {
            i++;
        }
        return line.substring(0, i);
    }
}
