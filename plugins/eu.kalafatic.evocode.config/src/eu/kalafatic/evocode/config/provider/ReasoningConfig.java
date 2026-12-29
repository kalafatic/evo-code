package eu.kalafatic.evocode.config.provider;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * Provider-neutral model reasoning configuration derived from existing runtime
 * configuration keys. Adapters translate the effective setting into the wire parameter
 * understood by their provider:
 * <ul>
 *   <li>Ollama: top-level {@code think} ({@code false} or effort level);</li>
 *   <li>OpenAI-compatible: {@code reasoning_effort} ({@code none}/low/medium/high);</li>
 *   <li>ENR: {@code reasoning} boolean plus {@code reasoningEffort}.</li>
 * </ul>
 *
 * <p>Accepted configuration keys are {@code reasoning} and {@code reasoningEffort}
 * (or {@code reasoning_effort}). Values {@code disabled}/{@code off}/{@code none}/
 * {@code false} disable reasoning; {@code low}/{@code medium}/{@code high} (or
 * {@code enabled}) enable it at that effort. Unknown values are ignored and fall back
 * to the provider default.</p>
 */
public final class ReasoningConfig {

    public static final String KEY = "reasoning";
    public static final String EFFORT_KEY = "reasoningEffort";
    public static final String EFFORT_SNAKE_KEY = "reasoning_effort";
    public static final String LEVEL_KEY = "reasoningLevel";

    /** Effective reasoning setting. */
    public record Effective(boolean configured, boolean enabled, String effort) {
        /** Diagnostic rendering of the effective setting. */
        public String effectiveValue() {
            if (!configured) {
                return "provider-default";
            }
            if (!enabled) {
                return "disabled";
            }
            return effort == null || effort.isBlank() ? "enabled" : effort;
        }
    }

    private ReasoningConfig() {
    }

    /** Parses the effective reasoning setting from a runtime configuration map. */
    public static Effective parse(Map<String, String> configuration) {
        if (configuration == null || configuration.isEmpty()) {
            return new Effective(false, true, null);
        }
        String raw = firstNonBlank(configuration, KEY, "reasoningMode", EFFORT_KEY,
                EFFORT_SNAKE_KEY, LEVEL_KEY);
        String effortValue = firstNonBlank(configuration, EFFORT_KEY, EFFORT_SNAKE_KEY,
                LEVEL_KEY);
        if (raw == null && effortValue == null) {
            return new Effective(false, true, null);
        }
        String primary = normalize(raw != null ? raw : effortValue);
        if (isDisabled(primary)) {
            return new Effective(true, false, null);
        }
        if (isEffort(primary)) {
            return new Effective(true, true, primary);
        }
        if (isEnabled(primary)) {
            String effort = normalize(effortValue);
            if (isDisabled(effort)) {
                return new Effective(true, false, null);
            }
            return new Effective(true, true, isEffort(effort) ? effort : null);
        }
        // Unknown primary value: fall back to an explicit effort key if valid.
        String effort = normalize(effortValue);
        if (isDisabled(effort)) {
            return new Effective(true, false, null);
        }
        if (isEffort(effort)) {
            return new Effective(true, true, effort);
        }
        return new Effective(false, true, null);
    }

    /** Diagnostic rendering of the effective reasoning setting. */
    public static String effectiveValue(Map<String, String> configuration) {
        return parse(configuration).effectiveValue();
    }

    /** Applies the reasoning setting to an Ollama chat payload. */
    public static void applyOllama(ObjectNode body, Map<String, String> configuration) {
        Effective effective = parse(configuration);
        if (!effective.configured()) {
            return;
        }
        if (!effective.enabled()) {
            body.put("think", false);
        } else if (effective.effort() != null) {
            body.put("think", effective.effort());
        } else {
            body.put("think", true);
        }
    }

    /** Applies the reasoning setting to an OpenAI-compatible chat payload. */
    public static void applyOpenAiCompatible(ObjectNode body,
                                             Map<String, String> configuration) {
        Effective effective = parse(configuration);
        if (!effective.configured()) {
            return;
        }
        if (!effective.enabled()) {
            body.put("reasoning_effort", "none");
        } else if (effective.effort() != null) {
            body.put("reasoning_effort", effective.effort());
        } else {
            body.put("reasoning_effort", "medium");
        }
    }

    /** Applies the reasoning setting to an ENR family chat payload. */
    public static void applyEnr(ObjectNode body, Map<String, String> configuration) {
        Effective effective = parse(configuration);
        if (!effective.configured()) {
            return;
        }
        body.put("reasoning", effective.enabled());
        if (effective.enabled() && effective.effort() != null) {
            body.put("reasoningEffort", effective.effort().toUpperCase(
                    java.util.Locale.ROOT));
        }
    }

    private static String firstNonBlank(Map<String, String> configuration,
                                        String... keys) {
        for (String key : keys) {
            String value = configuration.get(key);
            if (value != null && !value.isBlank()) {
                return value.strip();
            }
        }
        for (Map.Entry<String, String> entry : configuration.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null
                    || entry.getValue().isBlank()) {
                continue;
            }
            String normalizedKey = entry.getKey().strip().toLowerCase(
                    java.util.Locale.ROOT);
            for (String key : keys) {
                if (normalizedKey.equals(key.toLowerCase(java.util.Locale.ROOT))) {
                    return entry.getValue().strip();
                }
            }
        }
        return null;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.strip().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean isDisabled(String value) {
        return value.equals("disabled") || value.equals("disable") || value.equals("off")
                || value.equals("none") || value.equals("false") || value.equals("no")
                || value.equals("0");
    }

    private static boolean isEnabled(String value) {
        return value.equals("enabled") || value.equals("enable") || value.equals("on")
                || value.equals("true") || value.equals("yes") || value.equals("1");
    }

    private static boolean isEffort(String value) {
        return value.equals("low") || value.equals("medium") || value.equals("high");
    }
}
