package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.harness.orchestration.ToolArgumentRepair;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Schema-driven bounded tool argument repair (adapted from OpenCode MIT design). */
class ToolArgumentRepairTest {

    private static final String SCHEMA = """
            {"type":"object","properties":{
              "path":{"type":"string"},
              "limit":{"type":"integer"},
              "enabled":{"type":"boolean"},
              "tags":{"type":"array","items":{"type":"string"}},
              "nested":{"type":"object","properties":{"count":{"type":"integer"}}},
              "optionalNote":{"type":"string"}
            },"required":["path"]}
            """;

    @Test
    void repairsStringifiedObjectsNumbersBooleansAndNestedValues() {
        var result = ToolArgumentRepair.repairJson("search", """
                {"path":"src","limit":"20","enabled":"false","tags":"[\\"a\\",\\"b\\"]",
                 "nested":{"count":"7"},"optionalNote":null}
                """, SCHEMA);
        assertFalse(result.failed(), result.error());
        assertTrue(result.repaired());
        assertEquals("src", result.arguments().get("path"));
        assertEquals(20L, result.arguments().get("limit"));
        assertEquals(Boolean.FALSE, result.arguments().get("enabled"));
        assertEquals(List.of("a", "b"), result.arguments().get("tags"));
        assertEquals(Map.of("count", 7L), result.arguments().get("nested"));
        assertFalse(result.arguments().containsKey("optionalNote"),
                "optional null placeholder must be removed");
    }

    @Test
    void rejectsUnparseableOrNonObjectRootWithoutInventingArguments() {
        var result = ToolArgumentRepair.repairJson("search", "{bad json", SCHEMA);
        assertTrue(result.failed());
        assertTrue(result.arguments().isEmpty());
        var array = ToolArgumentRepair.repairJson("search", "[1,2]", SCHEMA);
        assertTrue(array.failed());
    }

    @Test
    void doesNotInventMissingRequiredValuesOrOverwriteValidArguments() {
        var result = ToolArgumentRepair.repairJson("search", "{\"path\":\"src\"}", SCHEMA);
        assertFalse(result.failed());
        assertFalse(result.repaired());
        assertEquals(Map.of("path", "src"), result.arguments());
        assertFalse(result.arguments().containsKey("limit"));
    }

    @Test
    void repairsStringifiedNestedObjectAndDictionaryValues() {
        var result = ToolArgumentRepair.repairMap("search",
                Map.of("path", "src", "nested", "{\"count\":\"12\"}"), SCHEMA);
        assertFalse(result.failed());
        assertEquals(Map.of("count", 12L), result.arguments().get("nested"));
    }
}
