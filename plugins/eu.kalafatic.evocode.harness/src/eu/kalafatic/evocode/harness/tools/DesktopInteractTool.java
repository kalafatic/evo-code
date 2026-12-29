package eu.kalafatic.evocode.harness.tools;

import eu.kalafatic.evocode.harness.desktop.DesktopAutomationService;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopResult;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Reversible desktop/GUI interaction through the existing ToolEngine. Semantic AT-SPI
 * operations are preferred; coordinate input is explicitly reported as
 * {@code visual_coordinate}. Persistent/destructive actions (Save/Apply/Delete/... and
 * {@code desktop_commit}) are refused here and must go through {@link DesktopCommitTool}
 * with explicit confirmation and the existing approval policy.
 */
public final class DesktopInteractTool implements Tool {

    private static final Set<String> WINDOW_ACTIONS = Set.of(
            "activate_window", "activate_application", "minimize_window",
            "maximize_window", "restore_window", "move_resize_window");
    private static final Set<String> ELEMENT_ACTIONS = Set.of(
            "focus_element", "activate_element", "set_element_value", "select_element",
            "toggle_element", "expand_element", "collapse_element", "scroll_element");
    private static final Set<String> INPUT_ACTIONS = Set.of(
            "click", "double_click", "right_click", "move", "drag", "scroll",
            "type_text", "press_key", "hotkey", "read_clipboard", "write_clipboard");

    private static final String SCHEMA = """
            {"type":"object","properties":{
              "action":{"type":"string","enum":[
                "activate_window","activate_application","minimize_window","maximize_window",
                "restore_window","move_resize_window","focus_element","activate_element",
                "set_element_value","select_element","toggle_element","expand_element",
                "collapse_element","scroll_element","click","double_click","right_click",
                "move","drag","scroll","type_text","press_key","hotkey","read_clipboard",
                "write_clipboard","wait_for_window","wait_for_element","reset_context"]},
              "windowId":{"type":"string"},"application":{"type":"string"},
              "title":{"type":"string"},"pid":{"type":"integer"},
              "ref":{"type":"string","description":"semantic element reference from desktop_inspect"},
              "actionName":{"type":"string","description":"optional accessibility action name"},
              "value":{"type":"string","description":"text/value for set_element_value"},
              "sensitive":{"type":"boolean","description":"redact text/value from audit and output"},
              "text":{"type":"string"},"key":{"type":"string"},"combination":{"type":"string"},
              "x":{"type":"integer"},"y":{"type":"integer"},"button":{"type":"integer"},
              "fromX":{"type":"integer"},"fromY":{"type":"integer"},
              "toX":{"type":"integer"},"toY":{"type":"integer"},"durationMs":{"type":"integer"},
              "amount":{"type":"integer"},"direction":{"type":"integer"},
              "verifyScreenshot":{"type":"boolean","description":"capture a verification screenshot after input"},
              "timeoutMs":{"type":"integer"},"risk":{"type":"string","enum":["reversible"]},
              "maxWidth":{"type":"integer"},"maxHeight":{"type":"integer"}
            },"required":["action"]}
            """;

    private final DesktopAutomationService service;
    private final AtomicBoolean cancelled = new AtomicBoolean();

    public DesktopInteractTool(DesktopAutomationService service) {
        this.service = service;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("desktop_interact",
                "Perform reversible desktop/GUI interaction through the shared "
                        + "DesktopAutomationService. Prefer semantic accessibility: use ref "
                        + "with focus_element/activate_element/set_element_value/select_element/"
                        + "toggle_element/expand_element/collapse_element/scroll_element; "
                        + "coordinate actions (click/double_click/right_click/move/drag/scroll) "
                        + "report strategy=visual_coordinate. Every operation reports whether "
                        + "it was verified; coordinate input is unverified unless "
                        + "verifyScreenshot=true. Persistent/destructive actions (Save, Apply, "
                        + "Delete, confirmation, close) require desktop_commit with explicit "
                        + "confirmation/approval. Sensitive text must set sensitive=true.",
                SCHEMA, false, ToolScope.SYSTEM);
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
    public Map<String, Object> redactArgumentsForAudit(Map<String, Object> arguments) {
        if (arguments == null) {
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>(arguments);
        boolean sensitive = Boolean.TRUE.equals(arguments.get("sensitive"))
                || "true".equalsIgnoreCase(String.valueOf(arguments.get("sensitive")));
        if (sensitive) {
            if (copy.containsKey("text")) {
                copy.put("text", "[REDACTED]");
            }
            if (copy.containsKey("value")) {
                copy.put("value", "[REDACTED]");
            }
        }
        return copy;
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        cancelled.set(false);
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        String action = DesktopToolSupport.string(args, "action", "");
        if (action.isBlank()) {
            return DesktopToolSupport.failure("INVALID_ARGUMENT", "action is required");
        }
        String risk = DesktopToolSupport.string(args, "risk", "reversible");
        if (risk != null && !risk.equalsIgnoreCase("reversible")) {
            return DesktopToolSupport.failure("APPROVAL_REQUIRED",
                    "desktop_interact only performs reversible interactions; use "
                            + "desktop_commit with confirm=true after explicit user approval "
                            + "for persistent/destructive actions");
        }
        String sessionId = context.session() != null ? context.session().getId() : "default";
        BooleanSupplier cancel = () -> cancelled.get() || context.isCancelled();
        try {
            if (WINDOW_ACTIONS.contains(action)) {
                return handleWindow(sessionId, action, args, cancel);
            }
            if (ELEMENT_ACTIONS.contains(action)) {
                return handleElement(sessionId, action, args, cancel);
            }
            if (INPUT_ACTIONS.contains(action)) {
                return handleInput(sessionId, action, args, cancel);
            }
            switch (action) {
                case "wait_for_window" -> {
                    String app = DesktopToolSupport.string(args, "application", null);
                    if (app == null) {
                        app = DesktopToolSupport.string(args, "query", null);
                    }
                    WindowInfo w = service.waitForWindow(sessionId, app,
                            DesktopToolSupport.string(args, "title", null),
                            DesktopToolSupport.integer(args, "pid"),
                            DesktopToolSupport.integer(args, "timeoutMs", 5000), cancel);
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("window", w);
                    data.put("strategy", "backend");
                    data.put("verification", "verified");
                    return ToolResult.ok(DesktopToolSupport.json(DesktopResult.ok(
                            "wait_for_window", "backend", "Window found: " + w.id(), data)));
                }
                case "wait_for_element" -> {
                    String ref = DesktopToolSupport.string(args, "ref", null);
                    if (ref == null) {
                        return DesktopToolSupport.failure("INVALID_ARGUMENT",
                                "ref is required for wait_for_element");
                    }
                    var info = service.waitForElement(sessionId, ref,
                            DesktopToolSupport.integer(args, "timeoutMs", 5000), cancel);
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("element", info);
                    data.put("strategy", "semantic");
                    data.put("verification", "verified");
                    return ToolResult.ok(DesktopToolSupport.json(DesktopResult.ok(
                            "wait_for_element", "semantic", "Element is showing", data)));
                }
                case "reset_context" -> {
                    service.resetSessionContext(sessionId);
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("strategy", "session_context");
                    data.put("verification", "reset");
                    return ToolResult.ok(DesktopToolSupport.json(DesktopResult.ok(
                            "reset_context", "session_context",
                            "Desktop session context reset (element references invalidated)",
                            data)));
                }
                default -> {
                    return DesktopToolSupport.failure("INVALID_ARGUMENT",
                            "Unsupported desktop_interact action: " + action);
                }
            }
        } catch (DesktopException e) {
            return DesktopToolSupport.failure(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            return DesktopToolSupport.failure("DESKTOP_ERROR",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private ToolResult handleWindow(String sessionId, String action, Map<String, Object> args,
                                    BooleanSupplier cancel) {
        String windowId = DesktopToolSupport.string(args, "windowId", null);
        String application = DesktopToolSupport.string(args, "application", null);
        String title = DesktopToolSupport.string(args, "title", null);
        Integer pid = DesktopToolSupport.integer(args, "pid");
        if ("activate_application".equals(action)) {
            String query = DesktopToolSupport.string(args, "query", application);
            if (query == null) {
                query = title;
            }
            if (query == null && pid != null) {
                query = String.valueOf(pid);
            }
            if (query == null) {
                return DesktopToolSupport.failure("INVALID_ARGUMENT",
                        "query/application/title/pid required for activate_application");
            }
            application = query;
            windowId = null;
            title = null;
            pid = null;
        }
        if ("activate_window".equals(action)) {
            DesktopResult result = service.activateWindow(sessionId, windowId, application,
                    title, pid, cancel);
            return DesktopToolSupport.toToolResult(result);
        }
        DesktopResult result = service.windowControl(sessionId, action, windowId, application,
                title, pid, DesktopToolSupport.integer(args, "x"),
                DesktopToolSupport.integer(args, "y"),
                DesktopToolSupport.integer(args, "width"),
                DesktopToolSupport.integer(args, "height"), cancel);
        return DesktopToolSupport.toToolResult(result);
    }

    private ToolResult handleElement(String sessionId, String action, Map<String, Object> args,
                                     BooleanSupplier cancel) {
        String ref = DesktopToolSupport.string(args, "ref", null);
        if (ref == null) {
            return DesktopToolSupport.failure("ELEMENT_REFERENCE_REQUIRED",
                    "ref is required for semantic element action '" + action
                            + "'; find the element with desktop_inspect find_element first");
        }
        String lookupAction = "activate_element".equals(action) ? "activate_element" : action;
        DesktopResult result = service.elementOperation(sessionId, lookupAction, ref, args,
                false, cancel);
        return DesktopToolSupport.toToolResult(result);
    }

    private ToolResult handleInput(String sessionId, String action, Map<String, Object> args,
                                   BooleanSupplier cancel) {
        if ("click".equals(action)) {
            String ref = DesktopToolSupport.string(args, "ref", null);
            if (ref != null) {
                // Semantic click: same accessibility action as activate_element, reported
                // honestly as semantic strategy.
                Map<String, Object> merged = new LinkedHashMap<>(args);
                String actionName = merged.get("actionName") == null ? "click"
                        : String.valueOf(merged.get("actionName"));
                merged.put("actionName", actionName);
                DesktopResult semantic = service.elementOperation(sessionId,
                        "activate_element", ref, merged, false, cancel);
                return DesktopToolSupport.toToolResult(semantic);
            }
        }
        if (!"type_text".equals(action) && !"press_key".equals(action)
                && !"hotkey".equals(action) && !"read_clipboard".equals(action)
                && !"write_clipboard".equals(action)) {
            // Coordinates are validated by the service/backend; make missing coordinates
            // explicit instead of letting the tool silently fail.
            for (String required : requiredCoordinateKeys(action)) {
                if (args.get(required) == null) {
                    return DesktopToolSupport.failure("INVALID_ARGUMENT",
                            "Argument '" + required + "' is required for " + action);
                }
            }
        }
        DesktopResult result = service.inputOperation(sessionId, action, args, false, cancel);
        return DesktopToolSupport.toToolResult(result);
    }

    private static List<String> requiredCoordinateKeys(String action) {
        return switch (action) {
            case "click", "double_click", "right_click", "move", "scroll" ->
                    List.of("x", "y");
            case "drag" -> List.of("fromX", "fromY", "toX", "toY");
            default -> List.of();
        };
    }
}
