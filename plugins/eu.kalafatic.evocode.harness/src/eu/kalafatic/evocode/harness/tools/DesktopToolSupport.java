package eu.kalafatic.evocode.harness.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.harness.desktop.AtspiAccessibilityProvider;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationService;
import eu.kalafatic.evocode.harness.desktop.DesktopModels;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopResult;
import eu.kalafatic.evocode.harness.tool.ToolResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Shared argument/JSON helpers for the generic desktop tools. */
final class DesktopToolSupport {

    static final ObjectMapper MAPPER = new ObjectMapper();

    private DesktopToolSupport() {
    }

    static String string(Map<String, Object> args, String key, String fallback) {
        Object value = args == null ? null : args.get(key);
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? fallback : text.strip();
    }

    static Integer integer(Map<String, Object> args, String key) {
        Object value = args == null ? null : args.get(key);
        if (value == null || (value instanceof String text && text.isBlank())) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).strip());
        } catch (NumberFormatException e) {
            throw new DesktopException("INVALID_ARGUMENT",
                    "Argument '" + key + "' must be an integer");
        }
    }

    static int integer(Map<String, Object> args, String key, int fallback) {
        Integer value = integer(args, key);
        return value == null ? fallback : value;
    }

    static Boolean bool(Map<String, Object> args, String key) {
        Object value = args == null ? null : args.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        String text = String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        if (text.equals("true") || text.equals("1") || text.equals("yes")) {
            return true;
        }
        if (text.equals("false") || text.equals("0") || text.equals("no")) {
            return false;
        }
        return null;
    }

    static boolean bool(Map<String, Object> args, String key, boolean fallback) {
        Boolean value = bool(args, key);
        return value == null ? fallback : value;
    }

    static List<String> stringList(Map<String, Object> args, String key) {
        Object value = args == null ? null : args.get(key);
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item).strip());
                }
            }
            return List.copyOf(out);
        }
        if (value instanceof String text) {
            List<String> out = new ArrayList<>();
            for (String item : text.split(",")) {
                if (!item.isBlank()) {
                    out.add(item.strip());
                }
            }
            return List.copyOf(out);
        }
        return List.of(String.valueOf(value).strip());
    }

    static AtspiAccessibilityProvider.ScopeSelector selector(Map<String, Object> args) {
        String windowId = string(args, "windowId", null);
        String application = string(args, "application", null);
        String title = string(args, "title", null);
        Integer pid = integer(args, "pid");
        if (windowId == null && application == null && title == null && pid == null) {
            return AtspiAccessibilityProvider.ScopeSelector.active();
        }
        return new AtspiAccessibilityProvider.ScopeSelector(windowId, application, pid, title);
    }

    static AtspiAccessibilityProvider.ElementQuery elementQuery(Map<String, Object> args) {
        Set<String> required = new LinkedHashSet<>(stringList(args, "requiredStates"));
        required.addAll(stringList(args, "states"));
        Set<String> forbidden = new LinkedHashSet<>(stringList(args, "forbiddenStates"));
        return new AtspiAccessibilityProvider.ElementQuery(
                string(args, "role", null),
                string(args, "name", null),
                string(args, "nameContains", null),
                string(args, "descriptionContains", null),
                required, forbidden,
                bool(args, "enabled"),
                bool(args, "checked"),
                bool(args, "selected"),
                bool(args, "expanded"),
                bool(args, "focused"),
                bool(args, "showing"),
                integer(args, "maxDepth", 20),
                integer(args, "maxNodes", 1500));
    }

    static Bounds region(Map<String, Object> args) {
        Object raw = args == null ? null : args.get("region");
        if (raw == null) {
            return null;
        }
        Map<?, ?> map;
        if (raw instanceof Map<?, ?> candidate) {
            map = candidate;
        } else {
            try {
                map = MAPPER.readValue(String.valueOf(raw), Map.class);
            } catch (Exception e) {
                throw new DesktopException("INVALID_ARGUMENT",
                        "region must be an object with x, y, width, height");
            }
        }
        Integer x = toInt(map.get("x"));
        Integer y = toInt(map.get("y"));
        Integer w = toInt(map.get("width"));
        Integer h = toInt(map.get("height"));
        if (x == null || y == null || w == null || h == null) {
            throw new DesktopException("INVALID_ARGUMENT",
                    "region requires x, y, width, height");
        }
        if (w <= 0 || h <= 0) {
            throw new DesktopException("INVALID_ARGUMENT",
                    "region width and height must be positive");
        }
        return new Bounds(x, y, w, h);
    }

    private static Integer toInt(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return "{\"success\":false,\"error\":\"JSON serialization failed\"}";
        }
    }

    static List<String> imageAttachments(DesktopResult result) {
        if (result == null || result.data() == null) {
            return List.of();
        }
        Object raw = result.data().get("imageAttachments");
        if (raw instanceof List<?> list) {
            List<String> ids = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof String text && !text.isBlank()) {
                    ids.add(text);
                }
            }
            return List.copyOf(ids);
        }
        return List.of();
    }

    static ToolResult toToolResult(DesktopResult result) {
        String json = json(result);
        List<String> images = imageAttachments(result);
        if (result.success()) {
            return ToolResult.ok(json, images);
        }
        String error = result.error() == null || result.error().isBlank()
                ? result.message() : result.error();
        return new ToolResult(false, json, error, images);
    }

    static ToolResult failure(String code, String error) {
        return ToolResult.failure((code == null || code.isBlank() ? "DESKTOP_ERROR" : code)
                + ": " + (error == null ? "Desktop operation failed" : error));
    }

    static Map<String, Object> resultMap(String operation, Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("operation", operation);
        out.put("result", value);
        return out;
    }
}
