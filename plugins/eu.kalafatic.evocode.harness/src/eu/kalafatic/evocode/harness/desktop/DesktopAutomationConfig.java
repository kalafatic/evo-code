package eu.kalafatic.evocode.harness.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import eu.kalafatic.evocode.config.system.EvoCodeConfigurationService;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Desktop automation configuration. Defaults live in the existing EVO-Code configuration
 * JSON ({@code desktop} section); system properties / environment overrides
 * ({@code evo-code.desktop.*} / {@code EVO_CODE_DESKTOP_*}) allow diagnostics and tests without
 * duplicating configuration storage.
 */
public record DesktopAutomationConfig(
        boolean enabled,
        String backend,
        boolean accessibilityEnabled,
        int screenshotMaxWidth,
        int screenshotMaxHeight,
        int operationTimeoutMs,
        String verificationPolicy,
        List<String> allowedApplications,
        boolean allowVisualDestructive
) {
    public static final String BACKEND_AUTO = "auto";
    public static final String BACKEND_X11 = "x11";
    public static final String BACKEND_WAYLAND = "wayland";
    public static final String BACKEND_DISABLED = "disabled";
    public static final String VERIFY_SEMANTIC_THEN_VISUAL = "semantic_then_visual";
    public static final String VERIFY_SEMANTIC_ONLY = "semantic_only";
    public static final String VERIFY_VISUAL = "visual";
    public static final String VERIFY_NONE = "none";

    public DesktopAutomationConfig {
        backend = backend == null || backend.isBlank() ? BACKEND_AUTO
                : backend.strip().toLowerCase(Locale.ROOT);
        if (!List.of(BACKEND_AUTO, BACKEND_X11, BACKEND_WAYLAND, BACKEND_DISABLED)
                .contains(backend)) {
            backend = BACKEND_AUTO;
        }
        verificationPolicy = verificationPolicy == null || verificationPolicy.isBlank()
                ? VERIFY_SEMANTIC_THEN_VISUAL
                : verificationPolicy.strip().toLowerCase(Locale.ROOT);
        if (!List.of(VERIFY_SEMANTIC_THEN_VISUAL, VERIFY_SEMANTIC_ONLY, VERIFY_VISUAL,
                VERIFY_NONE).contains(verificationPolicy)) {
            verificationPolicy = VERIFY_SEMANTIC_THEN_VISUAL;
        }
        screenshotMaxWidth = Math.max(320, Math.min(7680, screenshotMaxWidth));
        screenshotMaxHeight = Math.max(240, Math.min(4320, screenshotMaxHeight));
        operationTimeoutMs = Math.max(500, Math.min(180_000, operationTimeoutMs));
        allowedApplications = allowedApplications == null ? List.of()
                : List.copyOf(allowedApplications);
    }

    public static DesktopAutomationConfig defaults() {
        return new DesktopAutomationConfig(true, BACKEND_AUTO, true, 1600, 1200,
                15_000, VERIFY_SEMANTIC_THEN_VISUAL, List.of(), false);
    }

    /** Loads configuration from existing EVO-Code JSON plus property/env overrides. */
    public static DesktopAutomationConfig load(Supplier<EvoCodeConfigurationService> service) {
        DesktopAutomationConfig base = defaults();
        EvoCodeConfigurationService configuration = service == null ? null : service.get();
        if (configuration != null) {
            try {
                String json = configuration.desktopConfigurationJson();
                JsonNode node = json == null || json.isBlank() ? null
                        : new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
                if (node != null && node.isObject()) {
                    List<String> apps = new ArrayList<>();
                    if (node.path("allowedApplications").isArray()) {
                        node.path("allowedApplications").forEach(a -> {
                            if (a.isTextual() && !a.asText().isBlank()) {
                                apps.add(a.asText());
                            }
                        });
                    }
                    base = new DesktopAutomationConfig(
                            node.path("enabled").asBoolean(base.enabled()),
                            node.path("backend").asText(base.backend()),
                            node.path("accessibilityEnabled").asBoolean(
                                    base.accessibilityEnabled()),
                            node.path("screenshotMaxWidth").asInt(base.screenshotMaxWidth()),
                            node.path("screenshotMaxHeight").asInt(base.screenshotMaxHeight()),
                            node.path("operationTimeoutMs").asInt(base.operationTimeoutMs()),
                            node.path("verificationPolicy").asText(base.verificationPolicy()),
                            apps,
                            node.path("allowVisualDestructive").asBoolean(false));
                }
            } catch (Exception ignored) {
                // configuration unavailable/invalid: defaults remain authoritative
            }
        }
        String backend = override("backend", base.backend());
        Boolean enabled = booleanOverride("enabled", base.enabled());
        Boolean accessibility = booleanOverride("accessibilityEnabled",
                base.accessibilityEnabled());
        int maxWidth = intOverride("screenshotMaxWidth", base.screenshotMaxWidth());
        int maxHeight = intOverride("screenshotMaxHeight", base.screenshotMaxHeight());
        int timeout = intOverride("operationTimeoutMs", base.operationTimeoutMs());
        String policy = override("verificationPolicy", base.verificationPolicy());
        List<String> apps = base.allowedApplications();
        String appsOverride = override("allowedApplications", null);
        if (appsOverride != null) {
            apps = new ArrayList<>();
            for (String item : appsOverride.split(",")) {
                if (!item.isBlank()) {
                    apps.add(item.strip());
                }
            }
        }
        Boolean visualDestructive = booleanOverride("allowVisualDestructive",
                base.allowVisualDestructive());
        return new DesktopAutomationConfig(enabled, backend, accessibility, maxWidth,
                maxHeight, timeout, policy, apps, visualDestructive);
    }

    private static String override(String key, String fallback) {
        String value = System.getProperty("evo-code.desktop." + key);
        if (value == null || value.isBlank()) {
            value = System.getenv("EVO_CODE_DESKTOP_" + key.replaceAll("([a-z])([A-Z])", "$1_$2")
                    .toUpperCase(Locale.ROOT));
        }
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static Boolean booleanOverride(String key, boolean fallback) {
        String value = override(key, null);
        if (value == null) {
            return fallback;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes", "on", "enabled" -> true;
            case "false", "0", "no", "off", "disabled" -> false;
            default -> fallback;
        };
    }

    private static int intOverride(String key, int fallback) {
        String value = override(key, null);
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
