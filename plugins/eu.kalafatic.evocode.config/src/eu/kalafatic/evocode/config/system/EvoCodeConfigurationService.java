package eu.kalafatic.evocode.config.system;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.config.provider.EnrProvider;
import eu.kalafatic.evocode.config.runtime.RuntimeInfo;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistry;
import eu.kalafatic.evocode.core.config.ConfigurationService;
import eu.kalafatic.evocode.core.config.CoreConfiguration;
import eu.kalafatic.evocode.core.log.EvoCodeLog;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Independent EVO-Code (engineering harness) configuration service.
 *
 * <p>EVO-Code owns its own configuration directory and files
 * ({@code <dataDir>/evo-code/config/evo-code-config.json} plus backups), schema,
 * defaults, validation, profiles, diagnostics, import/export and rollback. It never
 * reads or writes ENR configuration files. Runtime capability negotiation with ENR
 * is an explicit HTTP contract; ENR remains the owner of inference allocation and
 * EVO-Code remains the owner of harness decisions.</p>
 */
public final class EvoCodeConfigurationService {

    public static final String OWNER = "EVO-CODE";
    public static final int SCHEMA_VERSION = 1;
    public static final String CONFIG_FILE_NAME = "evo-code-config.json";
    public static final String BACKUP_DIR_NAME = "backups";

    private final Path dataDir;
    private final Path configDir;
    private final Path configFile;
    private final Path backupDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConfigurationService coreConfiguration;
    private final RuntimeRegistry runtimeRegistry;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4)).build();
    private volatile ObjectNode current;
    private volatile ObjectNode lastNegotiation;

    public EvoCodeConfigurationService(Path dataDir, ConfigurationService coreConfiguration,
                                       RuntimeRegistry runtimeRegistry) {
        this.dataDir = dataDir == null ? Path.of(System.getProperty("user.home"), ".evo-code")
                : dataDir;
        String override = System.getProperty("evo.code.config.dir");
        this.configDir = override == null || override.isBlank()
                ? this.dataDir.resolve("evo-code").resolve("config")
                : Path.of(override.strip());
        this.configFile = configDir.resolve(CONFIG_FILE_NAME);
        this.backupDir = configDir.resolve(BACKUP_DIR_NAME);
        this.coreConfiguration = coreConfiguration;
        this.runtimeRegistry = runtimeRegistry;
        try {
            Files.createDirectories(configDir);
            Files.createDirectories(backupDir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create EVO-Code configuration directory "
                    + configDir + ": " + e.getMessage(), e);
        }
        this.current = loadOrInitialize();
    }

    public Path configDirectory() {
        return configDir;
    }

    public Path configFile() {
        return configFile;
    }

    public Path backupDirectory() {
        return backupDir;
    }

    // ------------------------------------------------------------ defaults

    public static ObjectNode builtinDefaults(ObjectMapper mapper) {
        ObjectNode root = mapper.createObjectNode();
        root.put("owner", OWNER);
        root.put("schemaVersion", SCHEMA_VERSION);
        root.put("revision", 1);
        root.put("activeProfile", "DEFAULT");

        ObjectNode providers = root.putObject("providers");
        providers.set("enr", provider(mapper, "enr", "ENR — EVO Native Runtime",
                EnrProvider.DEFAULT_BASE_URL, "enr_rest", "runtime.enr.authToken", true));
        providers.set("ollama", provider(mapper, "ollama", "Ollama",
                EnrProvider.WELL_KNOWN_ENDPOINTS.contains(EnrProvider.DEFAULT_BASE_URL)
                        ? "http://127.0.0.1:11434" : "http://127.0.0.1:11434",
                "ollama_api", "runtime.ollama.apiKey", true));
        providers.set("openai-compatible", provider(mapper, "openai-compatible",
                "OpenAI-compatible endpoint", "https://api.openai.com/v1", "openai_chat",
                "runtime.openai.apiKey", false));

        ObjectNode models = root.putObject("models");
        models.put("defaultProvider", "enr");
        models.put("defaultModelAlias", "mimo-oracle");
        ObjectNode aliases = models.putObject("aliases");
        aliases.put("mimo-oracle", "MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0");
        aliases.put("nemotron", "nvidia_Nemotron-H-8B-Reasoning-128K-Q2_K");
        aliases.put("qwen3-coder-32k", "qwen3-coder-32k");
        aliases.put("qwen3-coder-128k", "qwen3-coder-128k");
        aliases.put("deepseek", "deepseek-moe-16b-base-q2_k");
        aliases.put("gemma", "gemma-3-270m-it-Q8_0");
        aliases.put("llama", "Llama-3.2-3B-Instruct-Q4_K_M");
        ObjectNode mapping = models.putObject("modelToProvider");
        for (String alias : List.of("mimo-oracle", "nemotron", "qwen3-coder-32k",
                "qwen3-coder-128k", "deepseek", "gemma", "llama")) {
            mapping.put(alias, "enr");
        }
        ObjectNode routes = models.putObject("routes");
        routes.set("mimo-oracle", route(mapper, "mimo-oracle", "enr", 32768, 4096,
                List.of("chat", "streaming", "tool_calling", "reasoning"), List.of("nemotron")));
        routes.set("nemotron", route(mapper, "nemotron", "enr", 32768, 4096,
                List.of("chat", "streaming", "tool_calling", "reasoning"), List.of("mimo-oracle")));
        routes.set("qwen3-coder-32k", route(mapper, "qwen3-coder-32k", "enr", 32768, 4096,
                List.of("chat", "streaming", "tool_calling", "reasoning"), List.of("qwen3-coder-128k")));
        routes.set("qwen3-coder-128k", route(mapper, "qwen3-coder-128k", "enr", 128000, 4096,
                List.of("chat", "streaming", "tool_calling", "reasoning"), List.of("qwen3-coder-32k")));
        routes.set("deepseek", route(mapper, "deepseek", "enr", 4096, 2048,
                List.of("chat", "streaming", "tool_calling", "reasoning"), List.of()));
        routes.set("gemma", route(mapper, "gemma", "enr", 8192, 2048,
                List.of("chat", "streaming"), List.of()));
        routes.set("llama", route(mapper, "llama", "enr", 32768, 4096,
                List.of("chat", "streaming", "tool_calling", "reasoning"), List.of()));
        ObjectNode agentModels = models.putObject("agentModels");
        agentModels.put("ARCHITECT", "mimo-oracle");
        agentModels.put("BUILD", "mimo-oracle");
        agentModels.put("TESTER", "mimo-oracle");
        agentModels.put("REVIEWER", "mimo-oracle");
        models.put("fallbackPolicy", "capability_then_alias_fallback");

        ObjectNode context = root.putObject("context");
        context.put("maxHarnessContextTokens", 32768);
        context.put("inputBudgetTokens", 24576);
        context.put("outputReservationTokens", 4096);
        context.put("toolSchemaReservationTokens", 2048);
        context.put("systemPromptReservationTokens", 2048);
        context.put("safetyMarginTokens", 1024);
        context.put("compactionEnabled", true);
        context.put("compactionThresholdPercent", 80);
        context.put("overflowBehavior", "negotiate_then_reduce_or_report_conflict");
        context.put("verifyRuntimeContext", true);

        ObjectNode generation = root.putObject("generation");
        generation.put("outputTokenBudget", 4096);
        generation.put("temperature", 0.2);
        generation.put("topP", 0.9);
        generation.put("topK", 40);
        generation.put("repetitionPenalty", 1.05);
        generation.set("stopSequences", mapper.createArrayNode());
        ObjectNode reasoning = generation.putObject("reasoning");
        reasoning.put("enabled", true);
        reasoning.put("defaultLevel", "medium");
        ArrayNode levels = reasoning.putArray("supportedLevels");
        levels.add("off").add("low").add("medium").add("high");
        reasoning.put("tokenBudget", 2048);
        generation.putObject("providerSpecific");

        ObjectNode tools = root.putObject("tools");
        tools.put("schemaVersion", 1);
        tools.put("parseMode", "native_then_json");
        tools.put("continuationEnabled", true);
        tools.put("errorRecovery", "retry_once_then_report");
        tools.put("timeoutSeconds", 120);
        tools.put("cancellation", true);
        ObjectNode loop = tools.putObject("loopDetection");
        loop.put("enabled", true);
        loop.put("maxRepeats", 3);
        loop.put("windowSize", 8);
        ArrayNode defs = tools.putArray("definitions");
        for (String tool : List.of("read_file", "write_file", "edit_file", "list_files",
                "search", "shell", "build", "test", "git_status", "git_diff", "delegate_task")) {
            ObjectNode d = defs.addObject();
            d.put("name", tool);
            d.put("enabled", true);
            d.put("schema", "{\"type\":\"object\"}");
        }

        ObjectNode orchestration = root.putObject("orchestration");
        orchestration.put("delegationEnabled", true);
        orchestration.put("maxDelegationDepth", 2);
        orchestration.put("childAgentTimeoutSeconds", 600);
        orchestration.put("parentChildCommunication", "structured_result");
        orchestration.put("failurePropagation", "fail_parent_on_required_child");
        orchestration.put("resultAggregation", "merge_with_conflicts");
        orchestration.put("independentVerification", true);
        orchestration.put("cancellation", "propagate");
        ObjectNode retries = orchestration.putObject("retries");
        retries.put("maxAttempts", 2);
        retries.put("backoffMs", 500);

        ObjectNode agents = root.putObject("agents");
        agents.set("ARCHITECT", agent(mapper, "ARCHITECT", "mimo-oracle", 32768, 4096,
                true, "high", 2048, 900, false, false, false, false, false, true,
                "workspace_read_only", true, 1, 600,
                "You are the ARCHITECT. Analyze the repository, design the solution, decompose the task and delegate implementation. Do not modify source files; produce architecture decisions and final acceptance criteria."));
        agents.set("BUILD", agent(mapper, "BUILD", "mimo-oracle", 32768, 4096,
                true, "medium", 2048, 1200, true, true, true, true, true, true,
                "workspace_read_write", false, 1, 900,
                "You are BUILD. Implement approved changes using existing ENR/EVO architecture conventions, compile, test and debug until verification passes. Preserve user changes and never run destructive Git operations."));
        agents.set("TESTER", agent(mapper, "TESTER", "mimo-oracle", 32768, 4096,
                true, "medium", 1024, 1200, false, true, true, true, true, false,
                "workspace_read_only", true, 0, 600,
                "You are TESTER. Independently execute builds, unit and integration tests, inspect logs and report PASS/FAIL/BLOCKED/NOT VERIFIED evidence. Source files are read-only; use OS-level workspace isolation for strict read-only enforcement."));
        agents.set("REVIEWER", agent(mapper, "REVIEWER", "nemotron", 32768, 4096,
                true, "high", 2048, 900, false, false, false, false, false, false,
                "workspace_read_only", true, 0, 600,
                "You are REVIEWER. Independently review code, architecture, security and regression risk read-only. Report concrete defects with evidence; do not modify source files."));

        ObjectNode desktop = root.putObject("desktop");
        desktop.put("enabled", true);
        desktop.put("backend", "auto");
        desktop.put("accessibilityEnabled", true);
        desktop.put("screenshotMaxWidth", 1600);
        desktop.put("screenshotMaxHeight", 1200);
        desktop.put("operationTimeoutMs", 15000);
        desktop.put("verificationPolicy", "semantic_then_visual");
        desktop.put("allowVisualDestructive", false);
        desktop.set("allowedApplications", mapper.createArrayNode());

        ObjectNode permissions = root.putObject("permissions");
        permissions.put("readWorkspace", true);
        permissions.put("writeWorkspace", true);
        permissions.put("shellExecution", false);
        permissions.put("processExecution", false);
        permissions.put("buildExecution", true);
        permissions.put("testExecution", true);
        permissions.put("agentDelegation", true);
        permissions.put("filesystemAccess", "workspace_only");
        ArrayNode workspaceRestrictions = permissions.putArray("workspaceRestrictions");
        workspaceRestrictions.add(System.getProperty("user.home") + "/git");
        permissions.put("destructiveOperationProtection", true);
        permissions.put("readOnlyAgentsRequireOsIsolation", true);
        permissions.put("shellRequiresWorkspaceSandbox", true);

        ObjectNode profiles = root.putObject("profiles");
        profiles.set("DEFAULT", profile(mapper,
                "Production default for professional software engineering, architecture, programming, debugging, testing and agent orchestration",
                mapper.createObjectNode()));
        ObjectNode architecture = mapper.createObjectNode();
        architecture.putObject("context").put("outputReservationTokens", 4096);
        architecture.putObject("orchestration").put("maxDelegationDepth", 2);
        ObjectNode archAgents = architecture.putObject("agents");
        archAgents.putObject("ARCHITECT").putObject("reasoning").put("level", "high");
        profiles.set("ARCHITECTURE", profile(mapper, "Architecture and design workload profile", architecture));
        ObjectNode programming = mapper.createObjectNode();
        programming.putObject("generation").put("outputTokenBudget", 4096);
        programming.putObject("orchestration").putObject("retries").put("maxAttempts", 3);
        profiles.set("PROGRAMMING", profile(mapper, "Programming and implementation workload profile", programming));
        ObjectNode testing = mapper.createObjectNode();
        testing.putObject("context").put("inputBudgetTokens", 16384);
        testing.putObject("permissions").put("buildExecution", true).put("testExecution", true);
        profiles.set("TESTING", profile(mapper, "Independent verification and regression profile", testing));
        ObjectNode review = mapper.createObjectNode();
        review.putObject("agents").putObject("REVIEWER").putObject("reasoning").put("level", "high");
        profiles.set("CODE_REVIEW", profile(mapper, "Read-only code and architecture review profile", review));
        ObjectNode longRunning = mapper.createObjectNode();
        longRunning.putObject("orchestration").put("childAgentTimeoutSeconds", 1800)
                .put("maxDelegationDepth", 3);
        longRunning.putObject("tools").put("timeoutSeconds", 600);
        profiles.set("LONG_RUNNING_AGENT", profile(mapper, "Long-running multi-step engineering profile", longRunning));
        profiles.set("MODEL_SPECIFIC", profile(mapper, "Model-specific profile marker; per-model routing stays authoritative", mapper.createObjectNode()));
        return root;
    }

    private static ObjectNode provider(ObjectMapper mapper, String type, String name,
                                       String endpoint, String protocol, String authReference,
                                       boolean enabled) {
        ObjectNode p = mapper.createObjectNode();
        p.put("type", type);
        p.put("name", name);
        p.put("endpoint", endpoint);
        p.put("protocol", protocol);
        p.put("authReference", authReference);
        p.put("connectTimeoutMs", 5000);
        p.put("requestTimeoutMs", 300000);
        p.put("streaming", true);
        p.put("toolCallSupport", true);
        p.put("enabled", enabled);
        ObjectNode retry = p.putObject("retryPolicy");
        retry.put("maxAttempts", 2);
        retry.put("backoffMs", 500);
        ObjectNode map = p.putObject("parameterMapping");
        map.put("model", "model");
        map.put("messages", "messages");
        map.put("tools", "tools");
        map.put("max_tokens", "max_tokens");
        return p;
    }

    private static ObjectNode route(ObjectMapper mapper, String alias, String provider,
                                    int requiredContext, int outputReservation,
                                    List<String> capabilities, List<String> fallbacks) {
        ObjectNode r = mapper.createObjectNode();
        r.put("alias", alias);
        r.put("provider", provider);
        r.put("requiredContext", requiredContext);
        r.put("reservedOutput", outputReservation);
        ArrayNode caps = r.putArray("requiredCapabilities");
        capabilities.forEach(caps::add);
        ArrayNode fb = r.putArray("fallbackModels");
        fallbacks.forEach(fb::add);
        return r;
    }

    private static ObjectNode agent(ObjectMapper mapper, String role, String model,
                                    int context, int outputBudget, boolean reasoning,
                                    String reasoningLevel, int reasoningBudget, int timeoutSeconds,
                                    boolean write, boolean shell, boolean process, boolean build,
                                    boolean test, boolean delegate, String filesystemAccess,
                                    boolean osIsolation, int maxDepth, int childTimeout,
                                    String instructions) {
        ObjectNode a = mapper.createObjectNode();
        a.put("role", role);
        a.put("model", model);
        a.put("contextTokens", context);
        a.put("outputBudget", outputBudget);
        a.put("timeoutSeconds", timeoutSeconds);
        a.put("systemPrompt", instructions);
        ObjectNode r = a.putObject("reasoning");
        r.put("enabled", reasoning);
        r.put("level", reasoningLevel);
        r.put("tokenBudget", reasoningBudget);
        ObjectNode p = a.putObject("permissions");
        p.put("read", true);
        p.put("write", write);
        p.put("shell", shell);
        p.put("process", process);
        p.put("build", build);
        p.put("test", test);
        p.put("delegate", delegate);
        p.put("filesystemAccess", filesystemAccess);
        p.put("osWorkspaceIsolation", osIsolation ? "required" : "optional");
        ObjectNode d = a.putObject("delegation");
        d.put("allowed", delegate);
        d.put("maxDepth", maxDepth);
        d.put("childTimeoutSeconds", childTimeout);
        return a;
    }

    private static ObjectNode profile(ObjectMapper mapper, String description, ObjectNode overrides) {
        ObjectNode p = mapper.createObjectNode();
        p.put("description", description);
        p.put("builtIn", true);
        p.set("overrides", overrides);
        return p;
    }

    // ------------------------------------------------------------ persistence

    private ObjectNode loadOrInitialize() {
        ObjectNode defaults = builtinDefaults(mapper);
        if (!Files.exists(configFile)) {
            writeAtomic(defaults);
            return defaults;
        }
        try {
            JsonNode parsed = mapper.readTree(Files.readString(configFile, StandardCharsets.UTF_8));
            if (parsed instanceof ObjectNode node) {
                ObjectNode merged = deepMerge(defaults, node);
                merged.put("owner", OWNER);
                int version = merged.path("schemaVersion").asInt(0);
                merged.put("schemaVersion", Math.max(version, SCHEMA_VERSION));
                merged.put("revision", Math.max(1L, merged.path("revision").asLong(1)));
                if (!mapper.writeValueAsString(parsed).equals(mapper.writeValueAsString(merged))) {
                    backupCurrentFile("migration");
                    writeAtomic(merged);
                }
                return merged;
            }
        } catch (Exception e) {
            try {
                Files.copy(configFile, configDir.resolve(CONFIG_FILE_NAME + ".corrupt-"
                        + System.currentTimeMillis()), StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {
            }
            EvoCodeLog.error("config", "EVO-Code configuration was corrupt; restoring defaults", e);
        }
        writeAtomic(defaults);
        return defaults;
    }

    public synchronized ObjectNode snapshot() {
        ObjectNode out = current.deepCopy();
        out.set("effective", effectiveConfiguration(current));
        out.set("validation", validateInternal(current));
        out.set("diagnostics", diagnosticsInternal());
        out.put("configDirectory", configDir.toString());
        out.put("configFile", configFile.toString());
        out.set("defaults", builtinDefaults(mapper));
        return out;
    }

    public synchronized ObjectNode configuration() {
        return current.deepCopy();
    }

    /**
     * JSON string form of the desktop section, safe to consume from bundles that embed
     * their own Jackson jars (no cross-bundle Jackson type in the method signature).
     */
    public synchronized String desktopConfigurationJson() {
        JsonNode desktop = current.path("desktop");
        return desktop.isObject() ? desktop.toString() : "{}";
    }

    public synchronized ObjectNode effectiveConfiguration() {
        return effectiveConfiguration(current);
    }

    public ObjectNode effectiveConfiguration(ObjectNode config) {
        ObjectNode out = config.deepCopy();
        String active = out.path("activeProfile").asText("DEFAULT");
        JsonNode profile = out.path("profiles").path(active);
        if (profile.isObject()) {
            ObjectNode overrides = profile.path("overrides").isObject()
                    ? (ObjectNode) profile.path("overrides") : mapper.createObjectNode();
            out = deepMerge(out, overrides);
        }
        out.put("activeProfile", active);
        return out;
    }

    // ------------------------------------------------------------ validation

    public synchronized ObjectNode validate(JsonNode proposed) {
        return validateInternal(proposed instanceof ObjectNode node ? node : current);
    }

    private ObjectNode validateInternal(ObjectNode config) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<ObjectNode> issues = new ArrayList<>();
        if (config == null) {
            add(issues, errors, "error", "$", "Configuration must be a JSON object");
        } else {
            if (config.has("owner") && !OWNER.equals(config.path("owner").asText())) {
                add(issues, errors, "error", "owner", "Configuration owner must be EVO-CODE");
            }
            int schema = config.path("schemaVersion").asInt(0);
            if (schema <= 0 || schema > SCHEMA_VERSION) {
                add(issues, errors, "error", "schemaVersion", "Unsupported schemaVersion " + schema);
            }
            String active = config.path("activeProfile").asText("");
            if (!config.path("profiles").has(active)) {
                add(issues, errors, "error", "activeProfile", "Active profile '" + active + "' does not exist");
            }
            ObjectNode context = object(config, "context");
            if (context == null) add(issues, errors, "error", "context", "Missing context section");
            else {
                int max = context.path("maxHarnessContextTokens").asInt(0);
                int input = context.path("inputBudgetTokens").asInt(0);
                int output = context.path("outputReservationTokens").asInt(0);
                int tool = context.path("toolSchemaReservationTokens").asInt(0);
                int prompt = context.path("systemPromptReservationTokens").asInt(0);
                int margin = context.path("safetyMarginTokens").asInt(0);
                if (max <= 0) add(issues, errors, "error", "context.maxHarnessContextTokens", "Must be positive");
                if (input <= 0) add(issues, errors, "error", "context.inputBudgetTokens", "Must be positive");
                if (output <= 0) add(issues, errors, "error", "context.outputReservationTokens", "Must be positive");
                if (tool < 0 || prompt < 0 || margin < 0) add(issues, errors, "error", "context.reservations", "Reservations cannot be negative");
                if (output + tool + prompt + margin >= max && max > 0) {
                    add(issues, warnings, "warning", "context.maxHarnessContextTokens",
                            "Reservations leave no room for input at maximum harness context");
                }
                if (input + output + tool + prompt > max && max > 0) {
                    add(issues, errors, "error", "context.inputBudgetTokens",
                            "Input budget plus reservations exceeds maximum harness context");
                }
                String overflow = context.path("overflowBehavior").asText("");
                if (!List.of("negotiate_then_reduce_or_report_conflict", "reduce", "reject")
                        .contains(overflow)) {
                    add(issues, errors, "error", "context.overflowBehavior", "Unsupported overflowBehavior");
                }
            }
            ObjectNode generation = object(config, "generation");
            if (generation == null) add(issues, errors, "error", "generation", "Missing generation section");
            else {
                if (generation.path("outputTokenBudget").asInt(0) <= 0) add(issues, errors, "error", "generation.outputTokenBudget", "Must be positive");
                double temp = generation.path("temperature").asDouble(-1);
                if (temp < 0 || temp > 2) add(issues, errors, "error", "generation.temperature", "Must be within [0, 2]");
                double topP = generation.path("topP").asDouble(-1);
                if (topP < 0 || topP > 1) add(issues, errors, "error", "generation.topP", "Must be within [0, 1]");
            }
            ObjectNode desktop = object(config, "desktop");
            if (desktop != null) {
                String backend = desktop.path("backend").asText("auto");
                if (!List.of("auto", "x11", "wayland", "disabled").contains(backend)) {
                    add(issues, errors, "error", "desktop.backend",
                            "Unsupported desktop backend: " + backend);
                }
                int maxW = desktop.path("screenshotMaxWidth").asInt(1600);
                int maxH = desktop.path("screenshotMaxHeight").asInt(1200);
                if (maxW < 320 || maxW > 7680) {
                    add(issues, warnings, "warning", "desktop.screenshotMaxWidth",
                            "Screenshot width is clamped to 320..7680");
                }
                if (maxH < 240 || maxH > 4320) {
                    add(issues, warnings, "warning", "desktop.screenshotMaxHeight",
                            "Screenshot height is clamped to 240..4320");
                }
                int timeout = desktop.path("operationTimeoutMs").asInt(15000);
                if (timeout < 500 || timeout > 180000) {
                    add(issues, warnings, "warning", "desktop.operationTimeoutMs",
                            "Operation timeout is clamped to 500..180000 ms");
                }
                String policy = desktop.path("verificationPolicy").asText(
                        "semantic_then_visual");
                if (!List.of("semantic_then_visual", "semantic_only", "visual", "none")
                        .contains(policy)) {
                    add(issues, errors, "error", "desktop.verificationPolicy",
                            "Unsupported desktop.verificationPolicy: " + policy);
                }
                JsonNode allowed = desktop.path("allowedApplications");
                if (allowed.isArray()) {
                    for (JsonNode entry : allowed) {
                        if (!entry.isTextual()) {
                            add(issues, warnings, "warning", "desktop.allowedApplications",
                                    "Entries should be application names/titles/pids as strings");
                            break;
                        }
                    }
                }
            }
            ObjectNode providers = object(config, "providers");
            if (providers == null || providers.isEmpty()) add(issues, errors, "error", "providers", "At least one provider is required");
            else {
                for (Iterator<String> it = providers.fieldNames(); it.hasNext(); ) {
                    String id = it.next();
                    ObjectNode p = object(providers, id);
                    if (p == null) continue;
                    if (p.path("endpoint").asText("").isBlank()) {
                        add(issues, errors, "error", "providers." + id + ".endpoint", "Provider endpoint is required");
                    }
                    String authRef = p.path("authReference").asText("");
                    if (authRef.startsWith("runtime.") && authRef.endsWith("apiKey")) {
                        // reference only; secret values are never stored in configuration
                    }
                }
            }
            ObjectNode models = object(config, "models");
            if (models == null) add(issues, errors, "error", "models", "Missing model routing section");
            else {
                String defaultAlias = models.path("defaultModelAlias").asText("");
                if (!defaultAlias.isBlank() && !models.path("aliases").has(defaultAlias)) {
                    add(issues, errors, "error", "models.defaultModelAlias", "Default model alias is not mapped");
                }
                if (models.path("modelToProvider").isObject()) {
                    for (Iterator<String> it = models.path("modelToProvider").fieldNames(); it.hasNext(); ) {
                        String alias = it.next();
                        String provider = models.path("modelToProvider").path(alias).asText("");
                        if (!providers.has(provider)) {
                            add(issues, errors, "error", "models.modelToProvider." + alias,
                                    "Mapped provider '" + provider + "' does not exist");
                        }
                    }
                }
                if (models.path("routes").isObject()) {
                    for (Iterator<String> it = models.path("routes").fieldNames(); it.hasNext(); ) {
                        String alias = it.next();
                        ObjectNode route = object(models.path("routes"), alias);
                        if (route != null && route.path("requiredContext").asInt(0) <= 0) {
                            add(issues, errors, "error", "models.routes." + alias + ".requiredContext", "Must be positive");
                        }
                    }
                }
            }
            ObjectNode agents = object(config, "agents");
            for (String role : List.of("ARCHITECT", "BUILD", "TESTER", "REVIEWER")) {
                ObjectNode agent = object(agents, role);
                if (agent == null) {
                    add(issues, errors, "error", "agents." + role, "Built-in default agent profile is required");
                    continue;
                }
                if (agent.path("contextTokens").asInt(0) <= 0) add(issues, errors, "error", "agents." + role + ".contextTokens", "Must be positive");
                if (agent.path("outputBudget").asInt(0) <= 0) add(issues, errors, "error", "agents." + role + ".outputBudget", "Must be positive");
                boolean readOnlyRole = List.of("ARCHITECT", "TESTER", "REVIEWER").contains(role);
                if (readOnlyRole && agent.path("permissions").path("write").asBoolean(false)) {
                    add(issues, errors, "error", "agents." + role + ".permissions.write",
                            "Read-only role must not be granted source write permission by default");
                }
                if (readOnlyRole && !"required".equals(agent.path("permissions").path("osWorkspaceIsolation").asText())) {
                    add(issues, errors, "error", "agents." + role + ".permissions.osWorkspaceIsolation",
                            "Strict read-only role requires OS-level workspace isolation");
                }
            }
            ObjectNode orchestration = object(config, "orchestration");
            if (orchestration == null) add(issues, errors, "error", "orchestration", "Missing orchestration section");
            else if (orchestration.path("maxDelegationDepth").asInt(0) <= 0) {
                add(issues, errors, "error", "orchestration.maxDelegationDepth", "Must be positive");
            }
            ObjectNode permissions = object(config, "permissions");
            if (permissions == null) add(issues, errors, "error", "permissions", "Missing permissions section");
            else {
                String fs = permissions.path("filesystemAccess").asText("");
                if (!List.of("workspace_only", "read_only_workspace", "restricted").contains(fs)) {
                    add(issues, errors, "error", "permissions.filesystemAccess", "Unsupported filesystemAccess policy");
                }
                if (!permissions.path("destructiveOperationProtection").asBoolean(false)) {
                    add(issues, warnings, "warning", "permissions.destructiveOperationProtection",
                            "Destructive operation protection is disabled");
                }
            }
            ObjectNode profiles = object(config, "profiles");
            if (profiles == null || profiles.isEmpty()) add(issues, errors, "error", "profiles", "At least one profile is required");
        }
        ObjectNode out = mapper.createObjectNode();
        out.put("valid", errors.isEmpty());
        ArrayNode arr = out.putArray("issues");
        for (ObjectNode issue : issues) arr.add(issue);
        out.put("errorCount", errors.size());
        out.put("warningCount", warnings.size());
        return out;
    }

    private void add(List<ObjectNode> issues, List<String> list, String severity,
                     String path, String message) {
        ObjectNode issue = mapper.createObjectNode();
        issue.put("severity", severity);
        issue.put("path", path);
        issue.put("message", message);
        issue.put("owner", OWNER);
        issues.add(issue);
        list.add(message);
    }

    private static ObjectNode object(JsonNode node, String field) {
        if (node == null) return null;
        JsonNode v = node.get(field);
        return v instanceof ObjectNode o ? o : null;
    }

    // ------------------------------------------------------------ lifecycle

    public synchronized ObjectNode save(JsonNode proposed, long expectedRevision) {
        if (!(proposed instanceof ObjectNode candidate)) {
            throw new IllegalArgumentException("Configuration must be a JSON object");
        }
        ObjectNode normalized = candidate.deepCopy();
        normalized.put("owner", OWNER);
        normalized.put("schemaVersion", SCHEMA_VERSION);
        ObjectNode validation = validateInternal(normalized);
        if (!validation.path("valid").asBoolean(false)) {
            ObjectNode res = mapper.createObjectNode();
            res.put("saved", false);
            res.set("validation", validation);
            return res;
        }
        long rev = current.path("revision").asLong(1);
        if (expectedRevision >= 0 && expectedRevision != rev) {
            throw new IllegalStateException("Configuration revision conflict: expected "
                    + expectedRevision + " but current revision is " + rev
                    + " (owned by EVO-CODE; reload and merge before saving)");
        }
        normalized.put("revision", rev + 1);
        backupCurrentFile("pre-save-r" + rev);
        writeAtomic(normalized);
        ObjectNode impacts = lifecycleImpacts(current, normalized);
        current = normalized;
        applyCoreConfiguration(current);
        ObjectNode res = mapper.createObjectNode();
        res.put("saved", true);
        res.put("revision", rev + 1);
        res.set("lifecycle", impacts);
        res.set("configuration", snapshot());
        return res;
    }

    private void applyCoreConfiguration(ObjectNode config) {
        if (coreConfiguration == null) return;
        try {
            CoreConfiguration core = coreConfiguration.getConfiguration();
            String provider = config.path("providers").path("enr").path("enabled").asBoolean(true)
                    ? "enr" : config.path("models").path("defaultProvider").asText(core.defaultProvider());
            String endpoint = config.path("providers").path(provider).path("endpoint")
                    .asText(config.path("providers").path("enr").path("endpoint").asText(core.providerEndpoint()));
            String modelAlias = config.path("models").path("defaultModelAlias").asText("");
            String model = config.path("models").path("aliases").path(modelAlias).asText("");
            CoreConfiguration updated = new CoreConfiguration(
                    core.dataDir(), core.workspacesDir(), core.artifactsDir(), core.logsDir(),
                    core.httpPort(), core.managementPort(), core.bindAddress(), core.nodeId(),
                    core.appVersion(), provider, endpoint, core.harnessType(),
                    core.agentRole(), model.isBlank() ? core.defaultModel() : model,
                    core.webServerEnabled(), core.webServerAutoStart());
            coreConfiguration.update(updated);
        } catch (RuntimeException e) {
            EvoCodeLog.warn("config", "EVO-Code configuration saved; core configuration sync skipped: "
                    + e.getMessage());
        }
    }

    public synchronized ObjectNode resetDefaults(long expectedRevision) {
        long rev = current.path("revision").asLong(1);
        if (expectedRevision >= 0 && expectedRevision != rev) {
            throw new IllegalStateException("Configuration revision conflict: expected "
                    + expectedRevision + " but current revision is " + rev);
        }
        ObjectNode defaults = builtinDefaults(mapper);
        defaults.put("revision", rev + 1);
        backupCurrentFile("pre-reset-r" + rev);
        writeAtomic(defaults);
        current = defaults;
        ObjectNode res = mapper.createObjectNode();
        res.put("reset", true);
        res.put("revision", rev + 1);
        res.set("configuration", snapshot());
        return res;
    }

    public synchronized ObjectNode exportConfiguration() {
        ObjectNode out = current.deepCopy();
        out.put("exportedAt", Instant.now().toString());
        out.put("owner", OWNER);
        ObjectNode meta = out.putObject("exportMetadata");
        meta.put("schemaVersion", SCHEMA_VERSION);
        meta.put("configDirectory", configDir.toString());
        return out;
    }

    public synchronized ObjectNode importConfiguration(JsonNode imported, long expectedRevision) {
        if (!(imported instanceof ObjectNode candidate)) {
            throw new IllegalArgumentException("Imported configuration must be a JSON object");
        }
        ObjectNode copy = candidate.deepCopy();
        for (String key : List.of("exportedAt", "exportMetadata", "defaults", "effective",
                "diagnostics", "validation", "configDirectory", "configFile", "owner")) {
            copy.remove(key);
        }
        return save(copy, expectedRevision);
    }

    public synchronized ArrayNode backups() {
        ArrayNode arr = mapper.createArrayNode();
        if (!Files.isDirectory(backupDir)) return arr;
        try (var stream = Files.list(backupDir)) {
            List<Path> files = stream.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .toList();
            for (Path file : files) {
                ObjectNode b = arr.addObject();
                b.put("id", file.getFileName().toString());
                b.put("createdAt", Files.getLastModifiedTime(file).toInstant().toString());
                b.put("bytes", Files.size(file));
            }
        } catch (IOException ignored) {
        }
        return arr;
    }

    public synchronized ObjectNode rollback(String backupId) {
        if (backupId == null || backupId.isBlank() || backupId.contains("/")
                || backupId.contains("\\") || backupId.contains("..")) {
            throw new IllegalArgumentException("Invalid backup id");
        }
        Path file = backupDir.resolve(backupId);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("Backup not found: " + backupId);
        }
        try {
            JsonNode parsed = mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
            if (!(parsed instanceof ObjectNode restored)) {
                throw new IllegalArgumentException("Backup is not an object");
            }
            ObjectNode validation = validateInternal(restored);
            if (!validation.path("valid").asBoolean(false)) {
                throw new IllegalArgumentException("Backup configuration is invalid: " + validation);
            }
            long rev = current.path("revision").asLong(1);
            restored.put("owner", OWNER);
            restored.put("schemaVersion", SCHEMA_VERSION);
            restored.put("revision", rev + 1);
            backupCurrentFile("pre-rollback-r" + rev);
            writeAtomic(restored);
            current = restored;
            applyCoreConfiguration(current);
            ObjectNode res = mapper.createObjectNode();
            res.put("rolledBack", true);
            res.put("backupId", backupId);
            res.put("revision", rev + 1);
            res.set("configuration", snapshot());
            return res;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read backup " + backupId + ": " + e.getMessage(), e);
        }
    }

    /**
     * Deletes one configuration backup by id after validating the id cannot escape the
     * backup directory. Used by unified CLEAN retention.
     */
    public synchronized boolean deleteBackup(String backupId) {
        if (backupId == null || backupId.isBlank() || backupId.contains("/")
                || backupId.contains("\\") || backupId.contains("..")) {
            throw new IllegalArgumentException("Invalid backup id");
        }
        Path file = backupDir.resolve(backupId).normalize();
        if (!file.startsWith(backupDir.normalize()) || !Files.isRegularFile(file)) {
            return false;
        }
        try {
            Files.deleteIfExists(file);
            return true;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to delete backup " + backupId + ": "
                    + e.getMessage(), e);
        }
    }

    private void backupCurrentFile(String reason) {
        if (!Files.isRegularFile(configFile)) return;
        try {
            Files.createDirectories(backupDir);
            String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
                    .withZone(ZoneOffset.UTC).format(Instant.now());
            String safe = reason.replaceAll("[^A-Za-z0-9_.-]", "_");
            Files.copy(configFile, backupDir.resolve("evo-code-config-" + stamp + "-" + safe + ".json"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to back up EVO-Code configuration: " + e.getMessage(), e);
        }
    }

    private void writeAtomic(ObjectNode config) {
        try {
            Files.createDirectories(configDir);
            Path tmp = configFile.resolveSibling(CONFIG_FILE_NAME + ".tmp-" + System.nanoTime());
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(config),
                    StandardCharsets.UTF_8);
            try {
                Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to persist EVO-Code configuration: " + e.getMessage(), e);
        }
    }

    private ObjectNode lifecycleImpacts(ObjectNode oldConfig, ObjectNode newConfig) {
        ObjectNode impacts = mapper.createObjectNode();
        boolean providerChange = !oldConfig.path("providers").equals(newConfig.path("providers"))
                || !oldConfig.path("models").path("modelToProvider")
                .equals(newConfig.path("models").path("modelToProvider"));
        boolean agentChange = !oldConfig.path("agents").equals(newConfig.path("agents"))
                || !oldConfig.path("orchestration").equals(newConfig.path("orchestration"));
        boolean serviceRestart = !oldConfig.path("providers").path("enr").path("endpoint")
                .equals(newConfig.path("providers").path("enr").path("endpoint"));
        impacts.put("appliesImmediately", !serviceRestart);
        impacts.put("requiresModelReload", false);
        impacts.put("requiresServiceRestart", serviceRestart);
        impacts.put("requiresAgentReload", agentChange);
        impacts.put("requiresApplicationRestart", false);
        impacts.put("owner", OWNER);
        impacts.put("message", serviceRestart
                ? "Provider endpoint change requires service restart or reconnect; no service is restarted automatically"
                : agentChange ? "Agent/orchestration changes apply to new sessions"
                : providerChange ? "Provider/model routing changes apply to new requests"
                : "Applies immediately to new requests");
        return impacts;
    }

    // ------------------------------------------------------------ diagnostics / negotiation

    public synchronized ObjectNode diagnostics() {
        return diagnosticsInternal();
    }

    private ObjectNode diagnosticsInternal() {
        ObjectNode diag = mapper.createObjectNode();
        diag.put("owner", OWNER);
        diag.put("revision", current.path("revision").asLong(1));
        diag.put("configDirectory", configDir.toString());
        diag.put("configFile", configFile.toString());
        diag.put("activeProfile", current.path("activeProfile").asText("DEFAULT"));
        diag.set("validation", validateInternal(current));
        diag.set("effective", effectiveConfiguration(current));
        diag.set("backups", backups());
        diag.put("enrEndpoint", resolveEnrEndpoint());
        if (lastNegotiation != null) {
            diag.set("lastNegotiation", lastNegotiation);
        } else {
            diag.putObject("lastNegotiation");
        }
        ObjectNode agents = diag.putObject("agents");
        ObjectNode configured = object(current, "agents");
        if (configured != null) {
            for (Iterator<String> it = configured.fieldNames(); it.hasNext(); ) {
                String role = it.next();
                ObjectNode a = object(configured, role);
                if (a != null) {
                    ObjectNode s = agents.putObject(role);
                    s.put("model", a.path("model").asText());
                    s.put("contextTokens", a.path("contextTokens").asInt());
                    s.put("readOnly", !a.path("permissions").path("write").asBoolean(false));
                    s.put("osWorkspaceIsolation", a.path("permissions").path("osWorkspaceIsolation").asText());
                }
            }
        }
        return diag;
    }

    private String resolveEnrEndpoint() {
        String override = System.getProperty("evo-code.enr.endpoint", "");
        if (!override.isBlank()) return stripSlash(override);
        if (runtimeRegistry != null) {
            Optional<RuntimeInfo> enr = runtimeRegistry.info(EnrProvider.DEFAULT_PROVIDER_ID);
            if (enr.isPresent() && enr.get().endpoint() != null && !enr.get().endpoint().isBlank()) {
                return stripSlash(enr.get().endpoint());
            }
        }
        ObjectNode providers = object(current, "providers");
        if (providers != null) {
            ObjectNode enr = object(providers, "enr");
            if (enr != null && !enr.path("endpoint").asText("").isBlank()) {
                return stripSlash(enr.path("endpoint").asText());
            }
        }
        return EnrProvider.DEFAULT_BASE_URL;
    }

    /** Negotiates effective runtime capabilities with ENR. ENR owns allocation; EVO-Code checks suitability. */
    public synchronized ObjectNode negotiate(JsonNode request) {
        ObjectNode req = request instanceof ObjectNode o ? o.deepCopy() : mapper.createObjectNode();
        ObjectNode effective = effectiveConfiguration(current);
        String model = req.path("model").asText(effective.path("models").path("defaultModelAlias").asText("mimo-oracle"));
        String resolvedAlias = model;
        JsonNode aliases = effective.path("models").path("aliases");
        String resolvedName = aliases.path(model).asText(model);
        if (!req.has("requiredContext")) {
            int required = effective.path("models").path("routes").path(model).path("requiredContext")
                    .asInt(effective.path("context").path("maxHarnessContextTokens").asInt(32768));
            req.put("requiredContext", required);
        }
        if (!req.has("reservedOutput")) {
            int reserved = effective.path("models").path("routes").path(model).path("reservedOutput")
                    .asInt(effective.path("context").path("outputReservationTokens").asInt(4096));
            req.put("reservedOutput", reserved);
        }
        if (!req.has("requiredCapabilities")) {
            JsonNode routeCaps = effective.path("models").path("routes").path(model).path("requiredCapabilities");
            if (routeCaps.isArray()) req.set("requiredCapabilities", routeCaps.deepCopy());
        }
        String providerId = effective.path("models").path("modelToProvider").path(model).asText("enr");
        String overrideEndpoint = System.getProperty("evo-code.enr.endpoint", "");
        String endpoint = "enr".equals(providerId) && !overrideEndpoint.isBlank()
                ? resolveEnrEndpoint()
                : effective.path("providers").path(providerId).path("endpoint")
                .asText(resolveEnrEndpoint());
        String enrModel = mappedEnrModel(model, resolvedName);
        req.put("model", enrModel);
        ObjectNode out = mapper.createObjectNode();
        out.put("owner", OWNER);
        out.put("requestedAlias", resolvedAlias);
        out.put("requestedEnrModel", enrModel);
        out.put("provider", providerId);
        out.put("enrEndpoint", stripSlash(endpoint));
        out.put("requiredContext", req.path("requiredContext").asInt());
        out.put("reservedOutput", req.path("reservedOutput").asInt());
        out.put("timestamp", Instant.now().toString());
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(
                            URI.create(stripSlash(endpoint) + "/api/v1/config/negotiate"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(req)))
                    .build();
            HttpResponse<String> response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            JsonNode enr = mapper.readTree(response.body());
            out.set("enr", enr);
            out.put("requestedContext", enr.path("requestedContext").asInt(req.path("requiredContext").asInt()));
            out.put("effectiveContext", enr.path("effectiveContext").asInt(0));
            out.put("availableInputContext", enr.path("availableInputContext").asInt(0));
            out.set("capabilities", enr.path("capabilities").isArray()
                    ? enr.path("capabilities").deepCopy() : mapper.createArrayNode());
            ArrayNode conflicts = out.putArray("conflicts");
            if (enr.path("conflicts").isArray()) {
                for (JsonNode c : enr.path("conflicts")) conflicts.add(c.deepCopy());
            }
            int requiredContext = req.path("requiredContext").asInt();
            boolean enrReady = "READY".equals(enr.path("status").asText());
            if (!enrReady || enr.path("effectiveContext").asInt(0) < requiredContext) {
                ObjectNode conflict = conflicts.addObject();
                conflict.put("field", "context");
                conflict.put("owner", "ENR");
                conflict.put("requested", requiredContext);
                conflict.put("effective", enr.path("effectiveContext").asInt(0));
                conflict.put("message", "ENR could not allocate the requested harness context; change ENR context/profile "
                        + "configuration or reduce EVO-Code requiredContext. Neither system silently overrides the other.");
                out.put("status", "CONFLICT");
                out.put("reason", enr.path("reason").asText("Runtime context does not satisfy harness requirement"));
            } else {
                out.put("status", "READY");
                out.put("reason", "ENR reports requested context and capabilities available");
                int harnessInputCap = effective.path("context").path("inputBudgetTokens").asInt(
                        enr.path("availableInputContext").asInt(0));
                out.put("harnessEffectiveInputContext",
                        Math.min(harnessInputCap, enr.path("availableInputContext").asInt(0)));
            }
        } catch (Exception e) {
            out.put("status", "UNREACHABLE");
            out.put("reason", "ENR negotiation failed at " + endpoint + ": " + e.getMessage());
            ArrayNode conflicts = out.putArray("conflicts");
            ObjectNode c = conflicts.addObject();
            c.put("field", "enr.endpoint");
            c.put("owner", "EVO-CODE");
            c.put("requested", endpoint);
            c.put("effective", "unreachable");
            c.put("message", "Check the ENR provider endpoint in EVO-Code Providers configuration and that ENR is running");
        }
        lastNegotiation = out.deepCopy();
        return out;
    }

    private static String mappedEnrModel(String alias, String resolvedName) {
        // The ENR negotiation API resolves model aliases and loaded model names itself;
        // prefer a known ENR profile alias when the harness aliases are ENR model names.
        String lower = alias == null ? "" : alias.toLowerCase(Locale.ROOT);
        if (lower.contains("mimo")) return "mimo-oracle";
        if (lower.contains("nemotron")) return "nemotron";
        if (lower.contains("qwen3-coder")) return "qwen3-coder";
        if (lower.contains("gemma")) return "gemma";
        if (lower.contains("deepseek")) return "deepseek";
        if (lower.contains("llama") || lower.contains("r1")) return "llama";
        if (lower.contains("qwen")) return "qwen";
        return resolvedName == null || resolvedName.isBlank() ? alias : resolvedName;
    }


    // ------------------------------------------------------------ string JSON facade (OSGi-safe across bundles)

    public synchronized String snapshotJson() {
        return snapshot().toString();
    }

    public synchronized String configurationJson() {
        return configuration().toString();
    }

    public synchronized String validateJson(String proposedJson) throws IOException {
        JsonNode proposed = proposedJson == null || proposedJson.isBlank()
                ? current : mapper.readTree(proposedJson);
        return validate(proposed).toString();
    }

    public synchronized String saveJson(String proposedJson, long expectedRevision) throws IOException {
        JsonNode proposed = mapper.readTree(proposedJson == null ? "{}" : proposedJson);
        return save(proposed, expectedRevision).toString();
    }

    public synchronized String resetJson(long expectedRevision) {
        return resetDefaults(expectedRevision).toString();
    }

    public synchronized String exportJson() {
        return exportConfiguration().toString();
    }

    public synchronized String importJson(String importedJson, long expectedRevision) throws IOException {
        JsonNode imported = mapper.readTree(importedJson == null ? "{}" : importedJson);
        return importConfiguration(imported, expectedRevision).toString();
    }

    public synchronized String backupsJson() {
        ObjectNode res = mapper.createObjectNode();
        res.set("backups", backups());
        res.put("backupDirectory", backupDirectory().toString());
        return res.toString();
    }

    public synchronized String rollbackJson(String backupId) {
        return rollback(backupId).toString();
    }

    public synchronized String diagnosticsJson() {
        ObjectNode res = mapper.createObjectNode();
        res.set("diagnostics", diagnostics());
        res.set("validation", validate(configuration()));
        return res.toString();
    }

    public synchronized String effectiveJson() {
        ObjectNode res = mapper.createObjectNode();
        res.put("owner", OWNER);
        res.set("effective", effectiveConfiguration());
        res.set("diagnostics", diagnostics());
        return res.toString();
    }

    public synchronized String negotiateJson(String requestJson) throws IOException {
        JsonNode req = requestJson == null || requestJson.isBlank()
                ? mapper.createObjectNode() : mapper.readTree(requestJson);
        return negotiate(req).toString();
    }

    public synchronized Optional<ObjectNode> lastNegotiation() {
        return Optional.ofNullable(lastNegotiation == null ? null : lastNegotiation.deepCopy());
    }

    private static ObjectNode deepMerge(ObjectNode base, ObjectNode overlay) {
        ObjectNode out = base.deepCopy();
        if (overlay == null) return out;
        for (Iterator<String> it = overlay.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            JsonNode value = overlay.get(key);
            JsonNode existing = out.get(key);
            if (existing instanceof ObjectNode eo && value instanceof ObjectNode vo) {
                out.set(key, deepMerge(eo, vo));
            } else {
                out.set(key, value.deepCopy());
            }
        }
        return out;
    }

    private static String stripSlash(String s) {
        String out = s == null ? "" : s.strip();
        while (out.endsWith("/")) out = out.substring(0, out.length() - 1);
        return out;
    }
}
