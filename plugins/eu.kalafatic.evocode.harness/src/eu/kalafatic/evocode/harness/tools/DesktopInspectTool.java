package eu.kalafatic.evocode.harness.tools;

import eu.kalafatic.evocode.core.service.AttachmentService;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationService;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopResult;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.ElementInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Read-only desktop inspection through the existing ToolEngine: capabilities, displays,
 * windows, active window, screenshots (stored through the existing attachment service),
 * accessibility tree, semantic element search/properties/values, bounded waits and
 * context status. Never mutates the desktop or application state.
 */
public final class DesktopInspectTool implements Tool {

    private static final String SCHEMA = """
            {"type":"object","properties":{
              "action":{"type":"string","enum":[
                "capabilities","get_displays","list_windows","get_active_window",
                "find_application","get_application_windows","capture_screenshot",
                "get_accessibility_tree","find_element","get_element_properties",
                "get_element_value","wait_for_window","get_context_status"]},
              "application":{"type":"string","description":"application/window name query"},
              "title":{"type":"string","description":"window title (exact or substring)"},
              "windowId":{"type":"string","description":"stable backend window id"},
              "pid":{"type":"integer","description":"process id"},
              "query":{"type":"string","description":"application/title/pid query"},
              "role":{"type":"string","description":"accessibility role filter (e.g. push button, check box, text, menu item, dialog, frame)"},
              "name":{"type":"string","description":"exact accessible name"},
              "nameContains":{"type":"string","description":"case-insensitive accessible name substring"},
              "descriptionContains":{"type":"string","description":"case-insensitive description substring"},
              "requiredStates":{"type":"array","items":{"type":"string"},"description":"all states must be present (e.g. enabled, showing, checked, selected)"},
              "forbiddenStates":{"type":"array","items":{"type":"string"}},
              "states":{"type":"array","items":{"type":"string"},"description":"alias for requiredStates"},
              "enabled":{"type":"boolean"},"checked":{"type":"boolean"},
              "selected":{"type":"boolean"},"expanded":{"type":"boolean"},
              "focused":{"type":"boolean"},"showing":{"type":"boolean"},
              "ref":{"type":"string","description":"element reference returned by find_element/get_accessibility_tree"},
              "maxDepth":{"type":"integer","description":"tree/search depth limit (default 20, maximum 20)"},
              "maxNodes":{"type":"integer","description":"tree/search node limit (default 600 for tree, 1500 for search)"},
              "maxValueChars":{"type":"integer","description":"bounded value text length"},
              "maxResults":{"type":"integer","description":"find_element result limit"},
              "region":{"type":"object","properties":{"x":{"type":"integer"},"y":{"type":"integer"},"width":{"type":"integer"},"height":{"type":"integer"}}},
              "maxWidth":{"type":"integer"},"maxHeight":{"type":"integer"},
              "includeBase64":{"type":"boolean","description":"include base64 only when no attachment service exists"},
              "timeoutMs":{"type":"integer","description":"bounded wait timeout"}
            },"required":["action"]}
            """;

    private final DesktopAutomationService service;
    @SuppressWarnings("unused")
    private final Supplier<AttachmentService> attachmentSupplier;
    private final AtomicBoolean cancelled = new AtomicBoolean();

    public DesktopInspectTool(DesktopAutomationService service,
                              Supplier<AttachmentService> attachmentSupplier) {
        this.service = service;
        this.attachmentSupplier = attachmentSupplier;
    }

    public DesktopInspectTool(DesktopAutomationService service) {
        this(service, () -> null);
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("desktop_inspect",
                "Read-only desktop/GUI inspection via a single shared DesktopAutomationService. "
                        + "Actions: capabilities, get_displays, list_windows, "
                        + "get_active_window, find_application, get_application_windows, "
                        + "capture_screenshot, get_accessibility_tree, find_element, "
                        + "get_element_properties, get_element_value, wait_for_window, "
                        + "get_context_status. Semantic AT-SPI inspection is preferred; "
                        + "screenshots are stored as session attachments and delivered to "
                        + "vision-capable models. Coordinates are in the virtual-desktop "
                        + "coordinate system reported by capabilities/get_displays. This tool "
                        + "never modifies the desktop.",
                SCHEMA, true, ToolScope.SYSTEM);
    }

    @Override
    public boolean supportsCancellation() {
        return true;
    }

    @Override
    public void cancel() {
        cancelled.set(true);
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        cancelled.set(false);
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        String action = DesktopToolSupport.string(args, "action", "");
        if (action.isBlank()) {
            return DesktopToolSupport.failure("INVALID_ARGUMENT", "action is required");
        }
        String sessionId = context.session() != null ? context.session().getId() : "default";
        BooleanSupplier cancel = () -> cancelled.get() || context.isCancelled();
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("operation", action);
            switch (action) {
                case "capabilities" -> {
                    var caps = service.capabilities();
                    result.put("capabilities", caps);
                    result.put("coordinateSystem",
                            "Virtual-desktop coordinates (origin and bounds from get_displays). "
                                    + "Use element references for semantic interaction; use "
                                    + "coordinates only when no semantic element is available.");
                    result.put("strategyOrder", List.of("semantic", "application_adapter",
                            "visual_coordinate"));
                    result.put("elementReferences",
                            "Element refs (el-N) are scoped to this EVO-Code session and "
                                    + "invalidated on window changes or after 30 minutes idle; "
                                    + "stale refs fail with STALE_ELEMENT_REFERENCE.");
                }
                case "get_displays" -> {
                    result.put("displays", service.displays());
                    result.put("virtualDesktop", virtualBounds());
                }
                case "list_windows" -> {
                    List<WindowInfo> windows = service.windows(sessionId);
                    result.put("windows", windows);
                    result.put("count", windows.size());
                }
                case "get_active_window" -> result.put("window",
                        service.activeWindow().orElse(null));
                case "find_application", "get_application_windows" -> {
                    String query = DesktopToolSupport.string(args, "query", null);
                    if (query == null) {
                        query = DesktopToolSupport.string(args, "application", null);
                    }
                    if (query == null) {
                        query = DesktopToolSupport.string(args, "title", null);
                    }
                    Integer pid = DesktopToolSupport.integer(args, "pid");
                    if (query == null && pid != null) {
                        query = String.valueOf(pid);
                    }
                    if (query == null) {
                        return DesktopToolSupport.failure("INVALID_ARGUMENT",
                                "query, application, title or pid is required");
                    }
                    List<WindowInfo> windows = service.findApplication(sessionId, query);
                    result.put("query", query);
                    result.put("windows", windows);
                    result.put("count", windows.size());
                }
                case "capture_screenshot" -> {
                    var shot = service.screenshot(sessionId,
                            new DesktopAutomationService.ScreenshotRequest(
                                    DesktopToolSupport.string(args, "windowId", null),
                                    DesktopToolSupport.region(args),
                                    DesktopToolSupport.integer(args, "maxWidth"),
                                    DesktopToolSupport.integer(args, "maxHeight"),
                                    DesktopToolSupport.bool(args, "includeBase64", false)),
                            cancel);
                    if (!shot.success()) {
                        return DesktopToolSupport.toToolResult(shot);
                    }
                    result.put("screenshot", shot.data());
                    List<String> images = DesktopToolSupport.imageAttachments(shot);
                    return ToolResult.ok(DesktopToolSupport.json(result), images);
                }
                case "get_accessibility_tree" -> {
                    Map<String, Object> tree = service.accessibilityTree(sessionId,
                            new DesktopAutomationService.TreeRequest(
                                    DesktopToolSupport.selector(args),
                                    DesktopToolSupport.integer(args, "maxDepth", 20),
                                    DesktopToolSupport.integer(args, "maxNodes", 600),
                                    DesktopToolSupport.integer(args, "maxValueChars", 500)),
                            cancel);
                    result.putAll(tree);
                }
                case "find_element" -> {
                    List<ElementInfo> matches = service.findElements(sessionId,
                            new DesktopAutomationService.FindRequest(
                                    DesktopToolSupport.selector(args),
                                    DesktopToolSupport.elementQuery(args),
                                    DesktopToolSupport.integer(args, "maxResults", 5)),
                            cancel);
                    result.put("matches", matches);
                    result.put("count", matches.size());
                    result.put("strategy", "semantic");
                }
                case "get_element_properties" -> {
                    String ref = DesktopToolSupport.string(args, "ref", null);
                    if (ref == null) {
                        return DesktopToolSupport.failure("INVALID_ARGUMENT", "ref is required");
                    }
                    ElementInfo info = service.elementProperties(sessionId, ref,
                            DesktopToolSupport.integer(args, "maxValueChars", 1000), cancel);
                    result.put("element", info);
                    result.put("strategy", "semantic");
                }
                case "get_element_value" -> {
                    String ref = DesktopToolSupport.string(args, "ref", null);
                    if (ref == null) {
                        return DesktopToolSupport.failure("INVALID_ARGUMENT", "ref is required");
                    }
                    result.putAll(service.elementValue(sessionId, ref, cancel));
                }
                case "wait_for_window" -> {
                    WindowInfo window = service.waitForWindow(sessionId,
                            DesktopToolSupport.string(args, "application", null),
                            DesktopToolSupport.string(args, "title", null),
                            DesktopToolSupport.integer(args, "pid"),
                            DesktopToolSupport.integer(args, "timeoutMs", 5000), cancel);
                    result.put("window", window);
                    result.put("strategy", "backend");
                    result.put("verification", "verified");
                }
                case "get_context_status" -> {
                    Map<String, Object> status = service.statusSnapshot(sessionId);
                    result.put("status", status);
                }
                default -> {
                    return DesktopToolSupport.failure("INVALID_ARGUMENT",
                            "Unsupported desktop_inspect action: " + action);
                }
            }
            return ToolResult.ok(DesktopToolSupport.json(result));
        } catch (DesktopException e) {
            return DesktopToolSupport.failure(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            return DesktopToolSupport.failure("DESKTOP_ERROR",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Object virtualBounds() {
        var displays = service.displays();
        if (displays.isEmpty()) {
            return null;
        }
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (var d : displays) {
            minX = Math.min(minX, d.bounds().x());
            minY = Math.min(minY, d.bounds().y());
            maxX = Math.max(maxX, d.bounds().x() + d.bounds().width());
            maxY = Math.max(maxY, d.bounds().y() + d.bounds().height());
        }
        return new eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds(minX, minY,
                maxX - minX, maxY - minY);
    }
}
