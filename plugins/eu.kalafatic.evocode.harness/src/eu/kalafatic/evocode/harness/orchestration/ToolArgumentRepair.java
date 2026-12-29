package eu.kalafatic.evocode.harness.orchestration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Schema-driven, bounded repair of model-supplied tool arguments.
 *
 * <p>Adapted from OpenCode's MIT-licensed {@code tool-input-repair} design
 * (schema-aware, unambiguous repairs only): stringified object/array roots, numeric and
 * boolean strings, nested fields/arrays/dictionaries, local {@code $defs}/{@code definitions}
 * references, and optional {@code null}/empty-object placeholders where the schema does not
 * accept them. The repair never invents required values, never accepts an unparseable root
 * as a successful call and never weakens validation/authorization; JSON Schema validation
 * and execution remain the authority in {@code ToolEngine}.</p>
 */
public final class ToolArgumentRepair {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_DEPTH = 6;

    /** Result of one repair attempt. */
    public record Result(Map<String, Object> arguments, boolean repaired,
                         String error, List<String> notes) {
        public boolean failed() {
            return error != null && !error.isBlank();
        }
    }

    private ToolArgumentRepair() {
    }

    /** Repairs a JSON argument object against a tool parameter JSON schema. */
    public static Result repairJson(String toolName, String argumentsJson, String schemaJson) {
        String json = argumentsJson == null || argumentsJson.isBlank()
                ? "{}" : argumentsJson.strip();
        JsonNode raw;
        try {
            raw = MAPPER.readTree(json);
        } catch (Exception e) {
            return new Result(Map.of(), false,
                    "Invalid JSON arguments for tool '" + toolName + "': " + e.getMessage(),
                    List.of());
        }
        if (raw == null || raw.isMissingNode() || raw.isNull()) {
            raw = MAPPER.createObjectNode();
        }
        if (!raw.isObject()) {
            return new Result(Map.of(), false,
                    "Arguments for tool '" + toolName + "' must be a JSON object", List.of());
        }
        return repairNode(toolName, raw, schemaJson);
    }

    /** Repairs an already parsed argument map against a tool parameter JSON schema. */
    public static Result repairMap(String toolName, Map<String, Object> arguments,
                                   String schemaJson) {
        Map<String, Object> input = arguments == null ? Map.of() : arguments;
        JsonNode raw = MAPPER.valueToTree(input);
        return repairNode(toolName, raw, schemaJson);
    }

    private static Result repairNode(String toolName, JsonNode raw, String schemaJson) {
        JsonNode schema;
        try {
            schema = schemaJson == null || schemaJson.isBlank()
                    ? MAPPER.createObjectNode() : MAPPER.readTree(schemaJson);
        } catch (Exception e) {
            schema = MAPPER.createObjectNode();
        }
        JsonNode rootSchema = schema;
        RepairTracker tracker = new RepairTracker();
        JsonNode repaired = repair(raw, schema, rootSchema, 0, tracker);
        if (repaired == null || !repaired.isObject()) {
            return new Result(Map.of(), tracker.repaired,
                    "Arguments for tool '" + toolName + "' must be a JSON object",
                    tracker.notes);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> converted = MAPPER.convertValue(repaired, LinkedHashMap.class);
        return new Result(converted, tracker.repaired, null, tracker.notes);
    }

    private static final class RepairTracker {
        boolean repaired;
        final List<String> notes = new ArrayList<>();

        void mark(String note) {
            repaired = true;
            if (notes.size() < 20) {
                notes.add(note);
            }
        }
    }

    private static JsonNode repair(JsonNode value, JsonNode schema, JsonNode root, int depth,
                                   RepairTracker tracker) {
        if (depth > MAX_DEPTH || value == null || value.isMissingNode()) {
            return value;
        }
        JsonNode resolved = resolveRef(schema, root, depth);
        if (resolved == null || !resolved.isObject()) {
            return value;
        }
        String type = effectiveType(resolved);
        if (type == null) {
            return value;
        }
        switch (type) {
            case "object" -> {
                JsonNode parsed = value;
                if (value.isTextual()) {
                    JsonNode candidate = parseJson(value.asText());
                    if (candidate != null && candidate.isObject()) {
                        parsed = candidate;
                        tracker.mark("stringified object parsed");
                    }
                }
                if (!parsed.isObject()) {
                    return value;
                }
                return repairObject(parsed, resolved, root, depth, tracker);
            }
            case "array" -> {
                JsonNode parsed = value;
                if (value.isTextual()) {
                    JsonNode candidate = parseJson(value.asText());
                    if (candidate != null && candidate.isArray()) {
                        parsed = candidate;
                        tracker.mark("stringified array parsed");
                    }
                }
                if (parsed.isArray()) {
                    return repairArray(parsed, resolved, root, depth, tracker);
                }
                return value;
            }
            case "integer" -> {
                if (value.isNumber()) {
                    if (value.isIntegralNumber()) {
                        return value;
                    }
                    if (value.isFloatingPointNumber() && value.asDouble() == Math.rint(value.asDouble())
                            && !Double.isInfinite(value.asDouble())) {
                        tracker.mark("number normalized to integer");
                        return MAPPER.getNodeFactory().numberNode(value.asLong());
                    }
                    return value;
                }
                if (value.isTextual()) {
                    String s = value.asText().strip();
                    if (s.matches("[-+]?\\d+")) {
                        try {
                            long parsed = Long.parseLong(s);
                            tracker.mark("numeric string parsed");
                            return MAPPER.getNodeFactory().numberNode(parsed);
                        } catch (NumberFormatException ignored) {
                            return value;
                        }
                    }
                }
                return value;
            }
            case "number" -> {
                if (value.isNumber()) {
                    return value;
                }
                if (value.isTextual()) {
                    String s = value.asText().strip();
                    if (s.matches("[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?")) {
                        try {
                            double parsed = Double.parseDouble(s);
                            if (Double.isFinite(parsed)) {
                                tracker.mark("numeric string parsed");
                                return MAPPER.getNodeFactory().numberNode(parsed);
                            }
                        } catch (NumberFormatException ignored) {
                            return value;
                        }
                    }
                }
                return value;
            }
            case "boolean" -> {
                if (value.isBoolean()) {
                    return value;
                }
                if (value.isTextual()) {
                    String s = value.asText().strip().toLowerCase(java.util.Locale.ROOT);
                    if ("true".equals(s) || "false".equals(s)) {
                        tracker.mark("boolean string parsed");
                        return MAPPER.getNodeFactory().booleanNode("true".equals(s));
                    }
                }
                return value;
            }
            case "string" -> {
                if (value.isTextual()) {
                    return value;
                }
                if (value.isNumber() || value.isBoolean()) {
                    tracker.mark("primitive converted to string");
                    return MAPPER.getNodeFactory().textNode(value.asText());
                }
                return value;
            }
            default -> {
                return value;
            }
        }
    }

    private static JsonNode repairObject(JsonNode value, JsonNode schema, JsonNode root,
                                         int depth, RepairTracker tracker) {
        ObjectNode result = MAPPER.createObjectNode();
        JsonNode properties = schema.path("properties");
        JsonNode required = schema.path("required");
        boolean closed = schema.path("additionalProperties").isBoolean()
                && !schema.path("additionalProperties").asBoolean();
        java.util.Set<String> requiredNames = new java.util.HashSet<>();
        if (required.isArray()) {
            required.forEach(n -> requiredNames.add(n.asText("")));
        }
        var fields = value.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            String name = entry.getKey();
            JsonNode current = entry.getValue();
            JsonNode fieldSchema = properties.path(name);
            boolean hasSchema = fieldSchema.isObject();
            boolean nullable = hasSchema && allowsNull(fieldSchema);
            if (!hasSchema) {
                if (closed && !requiredNames.contains(name)) {
                    tracker.mark("removed non-schema field '" + name + "'");
                    continue;
                }
                result.set(name, current);
                continue;
            }
            if (current == null || current.isNull()) {
                if (!nullable && !requiredNames.contains(name)) {
                    tracker.mark("removed null optional field '" + name + "'");
                    continue;
                }
                result.set(name, current == null ? MAPPER.nullNode() : current);
                continue;
            }
            if (current.isObject() && current.isEmpty() && !schemaTypeIncludes(fieldSchema, "object")
                    && !requiredNames.contains(name)) {
                tracker.mark("removed empty placeholder '" + name + "'");
                continue;
            }
            JsonNode repaired = repair(current, fieldSchema, root, depth + 1, tracker);
            result.set(name, repaired == null ? current : repaired);
        }
        return result;
    }

    private static JsonNode repairArray(JsonNode value, JsonNode schema, JsonNode root,
                                        int depth, RepairTracker tracker) {
        ArrayNode result = MAPPER.createArrayNode();
        JsonNode items = schema.path("items");
        for (JsonNode item : value) {
            JsonNode repaired = items.isObject()
                    ? repair(item, items, root, depth + 1, tracker) : item;
            result.add(repaired == null ? item : repaired);
        }
        return result;
    }

    private static JsonNode parseJson(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.strip();
        if (!(trimmed.startsWith("{") || trimmed.startsWith("["))) {
            return null;
        }
        try {
            return MAPPER.readTree(trimmed);
        } catch (Exception e) {
            return null;
        }
    }

    private static JsonNode resolveRef(JsonNode schema, JsonNode root, int depth) {
        JsonNode current = schema;
        int refs = 0;
        while (current != null && current.isObject() && current.path("$ref").isTextual()
                && refs++ <= MAX_DEPTH) {
            String ref = current.path("$ref").asText("");
            if (ref.startsWith("#/$defs/") || ref.startsWith("#/definitions/")) {
                String container = ref.startsWith("#/$defs/") ? "$defs" : "definitions";
                String name = ref.substring(ref.lastIndexOf('/') + 1)
                        .replace("~1", "/").replace("~0", "~");
                JsonNode target = root.path(container).path(name);
                if (target.isObject()) {
                    current = target;
                    continue;
                }
            }
            return schema;
        }
        return current;
    }

    private static String effectiveType(JsonNode schema) {
        JsonNode type = schema.path("type");
        if (type.isTextual()) {
            return type.asText("");
        }
        if (type.isArray()) {
            String single = null;
            for (JsonNode node : type) {
                String candidate = node.asText("");
                if ("null".equals(candidate)) {
                    continue;
                }
                if (single != null && !single.equals(candidate)) {
                    return null;
                }
                single = candidate;
            }
            return single;
        }
        return null;
    }

    private static boolean allowsNull(JsonNode schema) {
        JsonNode type = schema.path("type");
        if (type.isTextual() ? "null".equals(type.asText("")) : type.isArray()) {
            if (type.isArray()) {
                for (JsonNode node : type) {
                    if ("null".equals(node.asText(""))) {
                        return true;
                    }
                }
            }
        }
        return schema.path("nullable").asBoolean(false);
    }

    private static boolean schemaTypeIncludes(JsonNode schema, String wanted) {
        JsonNode type = schema.path("type");
        if (type.isTextual()) {
            return wanted.equals(type.asText(""));
        }
        if (type.isArray()) {
            for (JsonNode node : type) {
                if (wanted.equals(node.asText(""))) {
                    return true;
                }
            }
        }
        return false;
    }
}
