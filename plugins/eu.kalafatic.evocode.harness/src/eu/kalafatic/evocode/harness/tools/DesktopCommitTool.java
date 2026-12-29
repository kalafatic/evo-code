package eu.kalafatic.evocode.harness.tools;

import eu.kalafatic.evocode.harness.desktop.DesktopAutomationService;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopResult;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Persistent/destructive desktop operations (Save/Apply/Delete/confirmation/close).
 * Uses the existing approval model: this tool is a separate non-read-only ToolEngine tool
 * that can be included in the session's {@code blockedTools} approval policy and requires
 * an explicit {@code confirm=true} in addition to the existing session/RUNNING-state
 * checks. Destructive visual-coordinate clicks are refused unless the semantic element
 * reference is used (or the operator explicitly enables visual destructive operations in
 * configuration with confirmation). Close is polite (WM_DELETE_WINDOW/_NET_CLOSE_WINDOW),
 * never force-kill.
 */
public final class DesktopCommitTool implements Tool {

    private static final String SCHEMA = """
            {"type":"object","properties":{
              "action":{"type":"string","enum":[
                "activate_element","click_element","click","type_text","press_key","hotkey",
                "close_window"]},
              "confirm":{"type":"boolean","description":"must be true: explicit user/approval-confirmed action"},
              "risk":{"type":"string","enum":["persistent","destructive"],"description":"operation risk classification"},
              "windowId":{"type":"string"},"application":{"type":"string"},
              "title":{"type":"string"},"pid":{"type":"integer"},
              "ref":{"type":"string","description":"semantic element reference (required for destructive activation unless allowVisualDestructive)"},
              "actionName":{"type":"string"},
              "text":{"type":"string"},"sensitive":{"type":"boolean"},
              "key":{"type":"string"},"combination":{"type":"string"},
              "x":{"type":"integer"},"y":{"type":"integer"},"button":{"type":"integer"},
              "verifyScreenshot":{"type":"boolean"}
            },"required":["action","confirm"]}
            """;

    private final DesktopAutomationService service;
    private final AtomicBoolean cancelled = new AtomicBoolean();

    public DesktopCommitTool(DesktopAutomationService service) {
        this.service = service;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("desktop_commit",
                "Perform persistent or destructive desktop/GUI operations (Save/Apply/"
                        + "Delete/confirmation/close) through the shared DesktopAutomationService. "
                        + "Requires explicit confirm=true; use only after user approval and with "
                        + "the existing blockedTools approval policy. Prefer semantic element "
                        + "activation (ref) for destructive actions; visual-coordinate "
                        + "destructive clicks are refused unless explicitly enabled. close_window "
                        + "sends a polite close request and reports whether the window actually "
                        + "closed or a confirmation dialog may remain. Sensitive text must set "
                        + "sensitive=true.",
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
        boolean confirm = DesktopToolSupport.bool(args, "confirm", false);
        if (!confirm) {
            return DesktopToolSupport.failure("CONFIRMATION_REQUIRED",
                    "desktop_commit requires explicit confirm=true after user approval; "
                            + "no persistent/destructive GUI action was performed");
        }
        String risk = DesktopToolSupport.string(args, "risk", "persistent")
                .toLowerCase(Locale.ROOT);
        if (!risk.equals("persistent") && !risk.equals("destructive")) {
            risk = "persistent";
        }
        String sessionId = context.session() != null ? context.session().getId() : "default";
        BooleanSupplier cancel = () -> cancelled.get() || context.isCancelled();
        try {
            Map<String, Object> effectiveArgs = new LinkedHashMap<>(args);
            effectiveArgs.put("risk", risk);
            switch (action) {
                case "activate_element", "click_element" -> {
                    String ref = DesktopToolSupport.string(args, "ref", null);
                    if (ref == null) {
                        return DesktopToolSupport.failure("ELEMENT_REFERENCE_REQUIRED",
                                "Refusing persistent/destructive activation without a semantic "
                                        + "element reference (ref)");
                    }
                    String actionName = DesktopToolSupport.string(args, "actionName", null);
                    DesktopResult result = service.elementOperation(sessionId,
                            "activate_element", ref, effectiveArgs, true, cancel);
                    return DesktopToolSupport.toToolResult(result);
                }
                case "click" -> {
                    String ref = DesktopToolSupport.string(args, "ref", null);
                    if (ref != null) {
                        DesktopResult result = service.elementOperation(sessionId,
                                "activate_element", ref, effectiveArgs, true, cancel);
                        return DesktopToolSupport.toToolResult(result);
                    }
                    if ("destructive".equals(risk)
                            && !service.configuration().allowVisualDestructive()) {
                        return DesktopToolSupport.failure("SEMANTIC_CONFIRMATION_REQUIRED",
                                "Destructive visual-coordinate clicks are refused because a "
                                        + "visual recognition mistake must not confirm a "
                                        + "destructive action; use a semantic element ref "
                                        + "(or explicitly enable allowVisualDestructive in "
                                        + "desktop configuration)");
                    }
                    if (args.get("x") == null || args.get("y") == null) {
                        return DesktopToolSupport.failure("INVALID_ARGUMENT",
                                "x and y are required for coordinate click");
                    }
                    DesktopResult result = service.inputOperation(sessionId, "click",
                            effectiveArgs, true, cancel);
                    return DesktopToolSupport.toToolResult(result);
                }
                case "type_text", "press_key", "hotkey" -> {
                    DesktopResult result = service.inputOperation(sessionId, action,
                            effectiveArgs, true, cancel);
                    return DesktopToolSupport.toToolResult(result);
                }
                case "close_window" -> {
                    DesktopResult result = service.windowControl(sessionId, "close_window",
                            DesktopToolSupport.string(args, "windowId", null),
                            DesktopToolSupport.string(args, "application", null),
                            DesktopToolSupport.string(args, "title", null),
                            DesktopToolSupport.integer(args, "pid"),
                            null, null, null, null, cancel);
                    return DesktopToolSupport.toToolResult(result);
                }
                default -> {
                    return DesktopToolSupport.failure("INVALID_ARGUMENT",
                            "Unsupported desktop_commit action: " + action);
                }
            }
        } catch (DesktopException e) {
            return DesktopToolSupport.failure(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            return DesktopToolSupport.failure("DESKTOP_ERROR",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }
}
