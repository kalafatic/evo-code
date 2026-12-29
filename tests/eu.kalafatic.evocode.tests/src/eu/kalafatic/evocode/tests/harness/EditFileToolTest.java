package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tools.EditFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Aider-style whitespace-tolerant edit matching with ambiguity rejection. */
class EditFileToolTest {

    @TempDir
    Path temp;

    private ToolContext context() {
        return new ToolContext(null, null, temp, null, null, () -> false, m -> { });
    }

    @Test
    void appliesUniqueEditWhenOnlyLeadingIndentationDiffers() throws Exception {
        Path file = temp.resolve("A.java");
        Files.writeString(file, "class A {\n    int x = 1;\n}\n");
        EditFileTool tool = new EditFileTool();
        ToolResult result = tool.execute(context(), Map.of(
                "path", "A.java",
                "oldText", "int x = 1;",
                "newText", "int x = 2;"));
        assertTrue(result.success(), result.error());
        assertTrue(Files.readString(file).contains("    int x = 2;"),
                Files.readString(file));
    }

    @Test
    void rejectsAmbiguousWhitespaceMatchWithoutChangingFile() throws Exception {
        Path file = temp.resolve("B.java");
        String content = "class B {\n    int x = 1;\n    int x = 1;\n}\n";
        Files.writeString(file, content);
        EditFileTool tool = new EditFileTool();
        ToolResult result = tool.execute(context(), Map.of(
                "path", "B.java",
                "oldText", "        int x = 1;",
                "newText", "        int x = 3;"));
        assertFalse(result.success());
        assertTrue(Files.readString(file).equals(content),
                "ambiguous edit must not modify the file");
    }
}
