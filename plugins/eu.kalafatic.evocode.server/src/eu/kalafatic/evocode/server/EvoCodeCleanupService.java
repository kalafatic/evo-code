package eu.kalafatic.evocode.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.config.agent.AgentRegistry;
import eu.kalafatic.evocode.config.profile.ProfileRegistry;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistry;
import eu.kalafatic.evocode.config.system.EvoCodeConfigurationService;
import eu.kalafatic.evocode.core.config.ConfigurationService;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.service.CleanupAction;
import eu.kalafatic.evocode.core.service.CleanupCategory;
import eu.kalafatic.evocode.core.service.CleanupCategorySummary;
import eu.kalafatic.evocode.core.service.CleanupExecutionResult;
import eu.kalafatic.evocode.core.service.CleanupItem;
import eu.kalafatic.evocode.core.service.CleanupItemResult;
import eu.kalafatic.evocode.core.service.CleanupManifestSummary;
import eu.kalafatic.evocode.core.service.CleanupPreview;
import eu.kalafatic.evocode.core.service.CleanupScope;
import eu.kalafatic.evocode.core.service.CleanupService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.registry.HarnessRegistry;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Unified CLEAN implementation for EVO-Code (EVO-Code).
 *
 * <p>Retention: the 10 newest entries per applicable settings category are retained,
 * sorted by authoritative updatedAt descending; missing/invalid updatedAt falls back to
 * createdAt when valid, else epoch 0; ties are broken by stable identifier ascending.
 * Protected runtime/built-in configuration entries are retained and do not consume the
 * 10-entry retention budget.</p>
 *
 * <p>All destructive operations are previewed first, require explicit confirmation,
 * re-plan against live state, are idempotent, and produce an auditable manifest under
 * {@code <dataDir>/cleanup/manifests}. Active/blocked session and workspace references are
 * cancelled and removed as part of CLEAN metadata cleanup; no actual user Git working
 * tree, repository path or external model is ever deleted.</p>
 */
public final class EvoCodeCleanupService implements CleanupService {

    private static final String APPLICATION = "EVO-CODE";
    private static final int SETTINGS_KEEP = 10;
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,160}");
    private static final Set<String> PROTECTED_EVO_PROVIDERS = Set.of(
            "enr", "ollama", "openai-compatible");
    private static final Set<String> PROTECTED_EVO_AGENTS = Set.of(
            "ARCHITECT", "BUILD", "TESTER", "REVIEWER");

    private final Path dataDir;
    private final Path dbFile;
    private final Path manifestDir;
    private final Path attachmentsDir;
    private final Path candidatesDir;
    private final ConfigurationService configuration;
    private final Supplier<SessionService> sessionSupplier;
    private final Supplier<RuntimeRegistry> runtimeSupplier;
    private final Supplier<AgentRegistry> agentSupplier;
    private final Supplier<ProfileRegistry> profileSupplier;
    private final Supplier<HarnessRegistry> harnessSupplier;
    private final Supplier<EvoCodeConfigurationService> systemConfigSupplier;
    private final Supplier<SessionExecutor> sessionExecutorSupplier;
    private final ObjectMapper mapper = new ObjectMapper();
    private final SqliteDatabaseManager database;
    private volatile boolean schemaEnsured;

    public EvoCodeCleanupService(Path dataDir) {
        this(dataDir, null, () -> null, () -> null, () -> null, () -> null, () -> null,
                () -> null, () -> null);
    }

    public EvoCodeCleanupService(Path dataDir, ConfigurationService configuration) {
        this(dataDir, configuration, () -> null, () -> null, () -> null, () -> null,
                () -> null, () -> null, () -> null);
    }

    public EvoCodeCleanupService(Path dataDir, ConfigurationService configuration,
            Supplier<SessionService> sessionSupplier,
            Supplier<RuntimeRegistry> runtimeSupplier,
            Supplier<AgentRegistry> agentSupplier,
            Supplier<ProfileRegistry> profileSupplier,
            Supplier<HarnessRegistry> harnessSupplier,
            Supplier<EvoCodeConfigurationService> systemConfigSupplier,
            Supplier<SessionExecutor> sessionExecutorSupplier) {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir")
                .toAbsolutePath().normalize();
        this.dbFile = this.dataDir.resolve("evo-code.db");
        this.manifestDir = this.dataDir.resolve("cleanup").resolve("manifests");
        this.attachmentsDir = this.dataDir.resolve("attachments");
        this.candidatesDir = this.dataDir.resolve("candidates");
        this.configuration = configuration;
        this.sessionSupplier = sessionSupplier == null ? () -> null : sessionSupplier;
        this.runtimeSupplier = runtimeSupplier == null ? () -> null : runtimeSupplier;
        this.agentSupplier = agentSupplier == null ? () -> null : agentSupplier;
        this.profileSupplier = profileSupplier == null ? () -> null : profileSupplier;
        this.harnessSupplier = harnessSupplier == null ? () -> null : harnessSupplier;
        this.systemConfigSupplier = systemConfigSupplier == null ? () -> null
                : systemConfigSupplier;
        this.sessionExecutorSupplier = sessionExecutorSupplier == null ? () -> null
                : sessionExecutorSupplier;
        this.database = new SqliteDatabaseManager(dbFile);
    }

    // ------------------------------------------------------------ public API

    @Override
    public CleanupPreview preview(CleanupScope scope) {
        CleanupScope effective = scope == null ? CleanupScope.GLOBAL : scope;
        ensureSchema();
        Plan plan = buildPlan(effective, false);
        String operationId = newOperationId();
        Instant generatedAt = Instant.now();
        String planHash = planHash(plan.items);
        List<CleanupCategorySummary> summaries = summaries(plan);
        CleanupPreview preview = new CleanupPreview(APPLICATION, operationId, generatedAt,
                effective, SETTINGS_KEEP, planHash, summaries);
        try {
            List<ManifestRecord> records = new ArrayList<>();
            for (PlannedItem item : plan.items) {
                records.add(recordOf(item, "PENDING", ""));
            }
            writeManifest(operationId, effective, planHash, generatedAt, records,
                    "PREVIEW", Map.of("performed", false));
        } catch (Exception e) {
            EvoCodeLog.error("clean", "Failed to persist CLEAN preview manifest: "
                    + e.getMessage(), e);
        }
        return preview;
    }

    @Override
    public CleanupExecutionResult execute(String operationId, CleanupScope scope,
            boolean confirmed) {
        return execute(operationId, scope, confirmed, false);
    }

    @Override
    public CleanupExecutionResult execute(String operationId, CleanupScope scope,
            boolean confirmed, boolean force) {
        validateOperationId(operationId);
        if (!confirmed) {
            throw new IllegalArgumentException("CLEAN execution requires explicit confirmation "
                    + "(confirm=true)");
        }
        ensureSchema();
        Path manifest = manifestPath(operationId);
        if (!Files.isRegularFile(manifest)) {
            throw new IllegalArgumentException("Unknown CLEAN operation preview: "
                    + operationId + " (run preview first)");
        }
        JsonNode existing = readJson(manifest);
        if (existing != null && "COMPLETED".equals(existing.path("status").asText())) {
            return resultFromManifest(operationId, manifest, existing);
        }
        CleanupScope manifestScope = CleanupScope.parse(
                existing == null ? "" : existing.path("scope").asText("GLOBAL"));
        CleanupScope effective = scope == null ? manifestScope : scope;
        if (effective != manifestScope) {
            throw new IllegalArgumentException("CLEAN scope mismatch for operation "
                    + operationId + ": preview=" + manifestScope + ", execute=" + effective);
        }
        boolean effectiveForce = force || existing.path("forceDelete").asBoolean(false);
        Plan plan = buildPlan(effective, effectiveForce);
        String planHash = planHash(plan.items);
        Instant generatedAt = Instant.now();
        for (PlannedItem item : plan.items) {
            item.result = switch (item.item.action()) {
                case RETAIN -> "RETAINED";
                case BLOCK -> "BLOCKED";
                case EXCLUDE -> "EXCLUDED";
                case DELETE -> "PENDING";
            };
        }
        // Running manifest before destructive work (supports interruption/retry).
        try {
            List<ManifestRecord> running = new ArrayList<>();
            for (PlannedItem item : plan.items) {
                running.add(recordOf(item, item.result, ""));
            }
            Map<String, Object> runningMeta = new LinkedHashMap<>();
            runningMeta.put("inProgress", true);
            runningMeta.put("forceDelete", effectiveForce);
            writeManifest(operationId, effective, planHash, generatedAt, running,
                    "RUNNING", runningMeta);
        } catch (Exception e) {
            EvoCodeLog.warn("clean", "Failed to write RUNNING manifest: " + e.getMessage());
        }

        List<ManifestRecord> extras = new ArrayList<>();
        executeSettings(plan, extras);
        // CLEAN removes active/blocked session and workspace references as well; cancel
        // any running executions before deleting their metadata so no worker writes back.
        cancelActiveSessions(plan);
        executeDatabase(plan);
        executeFileOperations(plan);

        // Verification: re-plan same scope and ensure no DELETE objects remain.
        List<String> remainingDeletes = new ArrayList<>();
        try {
            Plan verify = buildPlan(effective, effectiveForce);
            for (PlannedItem item : verify.items) {
                if (item.item.action() == CleanupAction.DELETE) {
                    remainingDeletes.add(item.item.category() + ":" + item.item.id());
                }
            }
        } catch (Exception e) {
            remainingDeletes.add("verification_error:" + e.getMessage());
        }
        boolean dbIntegrityOk = true;
        if (Files.isRegularFile(dbFile)) {
            try {
                dbIntegrityOk = database.query(connection -> {
                    try (Statement st = connection.createStatement();
                         ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
                        return rs.next() && "ok".equalsIgnoreCase(rs.getString(1));
                    }
                });
            } catch (Exception e) {
                dbIntegrityOk = false;
            }
        }
        int failed = 0;
        int deleted = 0;
        List<ManifestRecord> finalRecords = new ArrayList<>();
        for (PlannedItem item : plan.items) {
            if ("FAILED".equals(item.result)) {
                failed++;
            }
            if (item.item.action() == CleanupAction.DELETE
                    && "DELETED".equals(item.result)) {
                deleted++;
            }
            finalRecords.add(recordOf(item, item.result == null ? "PENDING" : item.result,
                    item.failureReason));
        }
        finalRecords.addAll(extras);
        boolean verificationPassed = remainingDeletes.isEmpty() && dbIntegrityOk
                && failed == 0;
        String status;
        if (verificationPassed) {
            status = "COMPLETED";
        } else if (deleted > 0) {
            status = "PARTIAL";
        } else {
            status = "FAILED";
        }
        Map<String, Object> verification = new LinkedHashMap<>();
        verification.put("passed", verificationPassed);
        verification.put("dbIntegrityOk", dbIntegrityOk);
        verification.put("remainingDeletes", remainingDeletes);
        verification.put("forceDelete", effectiveForce);
        try {
            writeManifest(operationId, effective, planHash, generatedAt, finalRecords,
                    status, verification);
        } catch (Exception e) {
            EvoCodeLog.error("clean", "Failed to persist final CLEAN manifest: "
                    + e.getMessage(), e);
        }
        List<CleanupItemResult> results = new ArrayList<>();
        for (ManifestRecord record : finalRecords) {
            results.add(new CleanupItemResult(record.category, record.subCategory,
                    record.id, record.location, record.action, record.result,
                    record.failureReason));
        }
        return new CleanupExecutionResult(operationId, APPLICATION, Instant.now(), status,
                manifest.toAbsolutePath().toString(), results);
    }

    @Override
    public List<CleanupManifestSummary> listManifests() {
        List<CleanupManifestSummary> result = new ArrayList<>();
        if (!Files.isDirectory(manifestDir)) {
            return result;
        }
        List<Path> files;
        try (var stream = Files.list(manifestDir)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString())
                            .reversed())
                    .toList();
        } catch (IOException e) {
            return result;
        }
        for (Path file : files) {
            JsonNode node = readJson(file);
            if (node == null) {
                continue;
            }
            int toDelete = 0;
            int failed = 0;
            JsonNode entries = node.path("entries");
            if (entries.isArray()) {
                for (JsonNode entry : entries) {
                    if ("DELETE".equals(entry.path("action").asText())) {
                        toDelete++;
                    }
                    if ("FAILED".equals(entry.path("result").asText())) {
                        failed++;
                    }
                }
            }
            String id = node.path("operationId").asText(
                    file.getFileName().toString().replace(".json", ""));
            result.add(new CleanupManifestSummary(id,
                    node.path("application").asText(APPLICATION),
                    node.path("timestamp").asText(""),
                    node.path("status").asText(""),
                    file.toAbsolutePath().toString(), toDelete, failed));
        }
        return result;
    }

    @Override
    public Optional<String> readManifest(String operationId) {
        if (operationId == null || !SAFE_ID.matcher(operationId).matches()
                || operationId.contains("..")) {
            return Optional.empty();
        }
        Path file = manifestPath(operationId);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------ preview/summary

    private List<CleanupCategorySummary> summaries(Plan plan) {
        List<CleanupCategorySummary> summaries = new ArrayList<>();
        for (CleanupCategory category : CleanupCategory.values()) {
            List<CleanupItem> items = new ArrayList<>();
            for (PlannedItem planned : plan.items) {
                if (planned.item.category() == category) {
                    items.add(planned.item);
                }
            }
            summaries.add(CleanupCategorySummary.from(category, items));
        }
        return summaries;
    }

    private static String planHash(List<PlannedItem> items) {
        List<String> lines = new ArrayList<>();
        for (PlannedItem item : items) {
            CleanupItem i = item.item;
            lines.add(i.category() + "|" + i.subCategory() + "|" + i.id() + "|"
                    + i.action() + "|" + i.location());
        }
        lines.sort(String::compareTo);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(String.join("\n", lines)
                    .getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            return Integer.toHexString(lines.hashCode());
        }
    }

    private static String newOperationId() {
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
                .withZone(ZoneOffset.UTC).format(Instant.now());
        return "clean-" + stamp + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static void validateOperationId(String operationId) {
        if (operationId == null || !SAFE_ID.matcher(operationId).matches()
                || operationId.contains("..")) {
            throw new IllegalArgumentException("Invalid CLEAN operation id");
        }
    }

    // ------------------------------------------------------------ plan building

    private Plan buildPlan(CleanupScope scope, boolean force) {
        Plan plan = new Plan(scope);
        boolean includeSettings = scope.includes(CleanupCategory.SETTINGS);
        boolean includeSessions = scope.includes(CleanupCategory.SESSIONS);
        boolean includeChats = scope.includes(CleanupCategory.CHATS);
        boolean includeProjects = scope.includes(CleanupCategory.PROJECTS);
        boolean includeRepos = scope.includes(CleanupCategory.REPOSITORY_REGISTRATIONS);
        boolean includeModels = scope.includes(CleanupCategory.EVO_MODEL_REGISTRATIONS)
                || scope.includes(CleanupCategory.EVO_MODEL_ARTIFACTS);
        boolean includeCaches = scope.includes(CleanupCategory.CACHES)
                || includeSessions || includeChats || includeProjects;

        if (includeSettings) {
            planSettings(plan);
        }
        if (includeModels) {
            planModelBoundary(plan);
        }
        if (includeSettings || includeModels) {
            // no database discovery required for settings-only/model-boundary scopes
        }
        boolean dbNeeded = includeSessions || includeChats || includeProjects || includeRepos;
        if (dbNeeded) {
            planDatabase(plan, includeSessions, includeChats, includeProjects, includeRepos,
                    includeCaches, force);
        }
        if (scope == CleanupScope.GLOBAL || includeCaches) {
            planConfigTempCaches(plan);
        }
        return plan;
    }

    private static final class Plan {
        final CleanupScope scope;
        final List<PlannedItem> items = new ArrayList<>();
        final Set<String> sessionIdsToDelete = new LinkedHashSet<>();
        final Set<String> workspaceIdsToDelete = new LinkedHashSet<>();
        final Set<String> repositoryIdsToDelete = new LinkedHashSet<>();
        final Set<String> attachmentIdsToDelete = new LinkedHashSet<>();
        boolean sessionHistoryCleanup;

        Plan(CleanupScope scope) {
            this.scope = scope;
        }

        void add(CleanupItem item, String op, Map<String, String> params) {
            items.add(new PlannedItem(item, op, params));
        }
    }

    private static final class PlannedItem {
        final CleanupItem item;
        final String op;
        final Map<String, String> params;
        String result = "PENDING";
        String failureReason = "";

        PlannedItem(CleanupItem item, String op, Map<String, String> params) {
            this.item = item;
            this.op = op;
            this.params = params == null ? Map.of() : Map.copyOf(params);
        }

        boolean isDelete() {
            return item.action() == CleanupAction.DELETE;
        }
    }

    private static final class SettingEntry {
        final String id;
        final long updatedAt;
        final JsonNode node;

        SettingEntry(String id, long updatedAt, JsonNode node) {
            this.id = id;
            this.updatedAt = updatedAt;
            this.node = node;
        }
    }

    private static final class RetentionResult {
        final Set<String> retained = new LinkedHashSet<>();
        final Set<String> deleted = new LinkedHashSet<>();
    }

    private static RetentionResult retention(List<SettingEntry> entries,
            Set<String> protectedIds) {
        RetentionResult result = new RetentionResult();
        List<SettingEntry> sortable = new ArrayList<>();
        for (SettingEntry entry : entries) {
            if (protectedIds != null && protectedIds.contains(entry.id)) {
                result.retained.add(entry.id);
            } else {
                sortable.add(entry);
            }
        }
        sortable.sort((a, b) -> {
            int c = Long.compare(b.updatedAt, a.updatedAt);
            if (c != 0) {
                return c;
            }
            return a.id.compareTo(b.id);
        });
        for (int i = 0; i < sortable.size(); i++) {
            SettingEntry entry = sortable.get(i);
            if (i < SETTINGS_KEEP) {
                result.retained.add(entry.id);
            } else {
                result.deleted.add(entry.id);
            }
        }
        return result;
    }

    // ------------------------------------------------------------ settings plan

    private void planSettings(Plan plan) {
        planArrayFile(plan, dataDir.resolve("agents.json"), "agents", "agents",
                "agents.json");
        planArrayFile(plan, dataDir.resolve("profiles.json"), "profiles", "profiles",
                "profiles.json");
        planRuntimeSettings(plan);
        planHarnessSettings(plan);
        planEvoConfig(plan);
        Path coreConfig = dataDir.resolve("evo-code-config.json");
        if (Files.isRegularFile(coreConfig)) {
            plan.add(new CleanupItem(CleanupCategory.SETTINGS, "core-config",
                    "evo-code-config.json", coreConfig.toString(), size(coreConfig), 0,
                    CleanupAction.RETAIN,
                    "single core configuration document (not a multi-entry category)"),
                    null, Map.of());
        }
    }

    private void planArrayFile(Plan plan, Path file, String section, String subCategory,
            String label) {
        JsonNode root = readJson(file);
        if (root == null || !root.path(section).isArray()) {
            return;
        }
        List<SettingEntry> entries = new ArrayList<>();
        int index = 0;
        for (JsonNode node : root.path(section)) {
            entries.add(new SettingEntry(entryId(node, index), timestamp(node), node));
            index++;
        }
        if (entries.isEmpty()) {
            return;
        }
        RetentionResult rr = retention(entries, Set.of());
        for (SettingEntry entry : entries) {
            boolean delete = rr.deleted.contains(entry.id);
            Map<String, String> params = delete ? Map.of(
                    "file", file.toString(), "section", section, "mode", "array",
                    "id", entry.id) : Map.of();
            plan.add(new CleanupItem(CleanupCategory.SETTINGS, subCategory, entry.id,
                    file + "#" + section + "/" + entry.id, 0, entry.updatedAt,
                    delete ? CleanupAction.DELETE : CleanupAction.RETAIN,
                    delete ? "older than the 10 newest " + label
                            : "within the 10 newest " + label),
                    delete ? "JSON_FILE_UPDATE" : null, params);
        }
    }

    private void planRuntimeSettings(Plan plan) {
        Path file = dataDir.resolve("runtimes.json");
        JsonNode root = readJson(file);
        if (root == null || !root.path("runtimes").isArray()) {
            return;
        }
        List<SettingEntry> entries = new ArrayList<>();
        int index = 0;
        for (JsonNode node : root.path("runtimes")) {
            entries.add(new SettingEntry(entryId(node, index), timestamp(node), node));
            index++;
        }
        if (entries.isEmpty()) {
            return;
        }
        RetentionResult rr = retention(entries, Set.of());
        Set<String> deletedIds = rr.deleted;
        for (SettingEntry entry : entries) {
            boolean delete = deletedIds.contains(entry.id);
            Map<String, String> params = delete ? Map.of(
                    "file", file.toString(), "section", "runtimes", "mode", "array",
                    "id", entry.id) : Map.of();
            plan.add(new CleanupItem(CleanupCategory.SETTINGS, "runtimes", entry.id,
                    file + "#runtimes/" + entry.id, 0, entry.updatedAt,
                    delete ? CleanupAction.DELETE : CleanupAction.RETAIN,
                    delete ? "older than the 10 newest runtimes.json entries"
                            : "within the 10 newest runtimes.json entries"),
                    delete ? "JSON_FILE_UPDATE" : null, params);
        }
        if (configuration != null) {
            Set<String> keys;
            try {
                keys = configuration.secretKeys();
            } catch (RuntimeException e) {
                keys = Set.of();
            }
            for (String runtimeId : deletedIds) {
                for (String suffix : List.of("authToken", "apiKey")) {
                    String key = "runtime." + runtimeId + "." + suffix;
                    if (keys.contains(key)) {
                        plan.add(new CleanupItem(CleanupCategory.SETTINGS,
                                "runtime_credentials", key, "vault:" + key, 0, 0,
                                CleanupAction.DELETE,
                                "orphaned credential for deleted runtime settings"),
                                "VAULT_REMOVE", Map.of("key", key));
                    }
                }
            }
        }
    }

    private void planHarnessSettings(Plan plan) {
        Path file = dataDir.resolve("harnesses.json");
        JsonNode root = readJson(file);
        if (root == null) {
            return;
        }
        JsonNode enabled = root.path("enabled");
        if (enabled.isObject()) {
            List<SettingEntry> entries = new ArrayList<>();
            Iterator<Map.Entry<String, JsonNode>> it = enabled.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                entries.add(new SettingEntry(e.getKey(), timestamp(e.getValue()), e.getValue()));
            }
            RetentionResult rr = retention(entries, Set.of());
            for (SettingEntry entry : entries) {
                boolean delete = rr.deleted.contains(entry.id);
                Map<String, String> params = delete ? Map.of(
                        "file", file.toString(), "section", "enabled", "mode", "object",
                        "id", entry.id) : Map.of();
                plan.add(new CleanupItem(CleanupCategory.SETTINGS, "harnesses", entry.id,
                        file + "#enabled/" + entry.id, 0, entry.updatedAt,
                        delete ? CleanupAction.DELETE : CleanupAction.RETAIN,
                        delete ? "older than the 10 newest harness settings entries"
                                : "within the 10 newest harness settings entries"),
                        delete ? "JSON_FILE_UPDATE" : null, params);
            }
        }
        String defaultHarness = root.path("defaultHarnessId").asText("");
        if (!defaultHarness.isBlank()) {
            plan.add(new CleanupItem(CleanupCategory.SETTINGS, "harnesses",
                    "defaultHarnessId", file + "#defaultHarnessId", 0, 0,
                    CleanupAction.RETAIN, "active default harness selection"), null, Map.of());
        }
    }

    private void planEvoConfig(Plan plan) {
        EvoCodeConfigurationService service = systemConfigService();
        Path configFile = service != null ? service.configFile()
                : evoConfigDir().resolve(EvoCodeConfigurationService.CONFIG_FILE_NAME);
        Path backupDir = service != null ? service.backupDirectory()
                : evoConfigDir().resolve(EvoCodeConfigurationService.BACKUP_DIR_NAME);
        JsonNode root = readJson(configFile);
        boolean configWillChange = false;
        if (root != null && root.isObject()) {
            plan.add(new CleanupItem(CleanupCategory.SETTINGS, "evo-config",
                    "evo-code-config.json", configFile.toString(), size(configFile), 0,
                    CleanupAction.RETAIN, "current EVO-Code configuration document"),
                    null, Map.of());
            String activeProfile = root.path("activeProfile").asText("DEFAULT");
            configWillChange |= planConfigMap(plan, configFile, root, "providers",
                    "evo-config:providers", PROTECTED_EVO_PROVIDERS);
            Set<String> protectedProfiles = new HashSet<>();
            if (root.path("profiles").isObject()) {
                Iterator<Map.Entry<String, JsonNode>> it = root.path("profiles").fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    if (e.getValue().path("builtIn").asBoolean(false)
                            || e.getKey().equals(activeProfile)) {
                        protectedProfiles.add(e.getKey());
                    }
                }
            }
            configWillChange |= planConfigMap(plan, configFile, root, "profiles",
                    "evo-config:profiles", protectedProfiles);
            configWillChange |= planConfigMap(plan, configFile, root, "agents",
                    "evo-config:agents", PROTECTED_EVO_AGENTS);
            configWillChange |= planEvoModelConfig(plan, configFile, root);
        }
        // Backups: keep 10 newest; if config will be re-saved one new pre-save backup
        // takes one slot, so keep the newest 9 existing backups in the preview.
        if (Files.isDirectory(backupDir)) {
            List<Path> backups = listBackups(backupDir);
            int keep = configWillChange ? Math.max(0, SETTINGS_KEEP - 1) : SETTINGS_KEEP;
            for (int i = 0; i < backups.size(); i++) {
                Path file = backups.get(i);
                boolean delete = i >= keep;
                long modified = mtime(file);
                Map<String, String> params = delete ? Map.of(
                        "file", file.getFileName().toString()) : Map.of();
                plan.add(new CleanupItem(CleanupCategory.SETTINGS,
                        "evo-config:backups", file.getFileName().toString(),
                        file.toString(), size(file), modified,
                        delete ? CleanupAction.DELETE : CleanupAction.RETAIN,
                        delete ? "older than the 10 newest configuration backups"
                                : "within the 10 newest configuration backups"),
                        delete ? "EVO_BACKUP_DELETE" : null, params);
            }
        }
    }

    private boolean planConfigMap(Plan plan, Path configFile, JsonNode root,
            String section, String subCategory, Set<String> protectedIds) {
        JsonNode object = root.path(section);
        if (!object.isObject()) {
            return false;
        }
        List<SettingEntry> entries = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> it = object.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            entries.add(new SettingEntry(e.getKey(), timestamp(e.getValue()),
                    e.getValue()));
        }
        RetentionResult rr = retention(entries, protectedIds);
        boolean deletes = false;
        for (SettingEntry entry : entries) {
            boolean delete = rr.deleted.contains(entry.id);
            deletes |= delete;
            boolean isProtected = protectedIds != null && protectedIds.contains(entry.id);
            Map<String, String> params = delete ? Map.of(
                    "section", section, "id", entry.id) : Map.of();
            plan.add(new CleanupItem(CleanupCategory.SETTINGS, subCategory, entry.id,
                    configFile + "#" + section + "/" + entry.id, 0, entry.updatedAt,
                    delete ? CleanupAction.DELETE : CleanupAction.RETAIN,
                    delete ? "older than the 10 newest " + subCategory
                            : isProtected ? "protected built-in/active configuration entry"
                            : "within the 10 newest " + subCategory),
                    delete ? "EVO_CONFIG_ENTRY" : null, params);
        }
        return deletes;
    }

    private boolean planEvoModelConfig(Plan plan, Path configFile, JsonNode root) {
        JsonNode models = root.path("models");
        if (!models.isObject() || !models.path("aliases").isObject()) {
            return false;
        }
        JsonNode aliases = models.path("aliases");
        JsonNode routes = models.path("routes");
        Set<String> protectedAliases = new HashSet<>();
        String defaultAlias = models.path("defaultModelAlias").asText("");
        if (!defaultAlias.isBlank()) {
            protectedAliases.add(defaultAlias);
        }
        if (models.path("agentModels").isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = models.path("agentModels").fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                String alias = e.getValue().asText("");
                if (!alias.isBlank()) {
                    protectedAliases.add(alias);
                }
            }
        }
        List<SettingEntry> entries = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> it = aliases.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode route = routes.path(e.getKey());
            long updatedAt = route.isObject() ? timestamp(route) : timestamp(e.getValue());
            entries.add(new SettingEntry(e.getKey(), updatedAt, e.getValue()));
        }
        RetentionResult rr = retention(entries, protectedAliases);
        boolean deletes = false;
        for (SettingEntry entry : entries) {
            boolean delete = rr.deleted.contains(entry.id);
            deletes |= delete;
            Map<String, String> params = delete ? Map.of(
                    "section", "models.aliases", "id", entry.id) : Map.of();
            plan.add(new CleanupItem(CleanupCategory.SETTINGS,
                    "evo-config:model-aliases", entry.id,
                    configFile + "#models.aliases/" + entry.id, 0, entry.updatedAt,
                    delete ? CleanupAction.DELETE : CleanupAction.RETAIN,
                    delete ? "older than the 10 newest model alias configurations"
                            : protectedAliases.contains(entry.id)
                            ? "protected default/agent-referenced model alias"
                            : "within the 10 newest model alias configurations"),
                    delete ? "EVO_CONFIG_ENTRY" : null, params);
        }
        Set<String> keptAliases = new LinkedHashSet<>(rr.retained);
        // modelToProvider / routes entries not backed by a retained alias are orphaned.
        for (String mapName : List.of("modelToProvider", "routes")) {
            JsonNode map = models.path(mapName);
            if (!map.isObject()) {
                continue;
            }
            Iterator<Map.Entry<String, JsonNode>> mit = map.fields();
            while (mit.hasNext()) {
                Map.Entry<String, JsonNode> e = mit.next();
                String key = e.getKey();
                boolean aliasRetained = keptAliases.contains(key)
                        && !rr.deleted.contains(key);
                if (!aliasRetained) {
                    deletes = true;
                    String section = "models." + mapName;
                    plan.add(new CleanupItem(CleanupCategory.SETTINGS,
                            "evo-config:model-routes", key,
                            configFile + "#" + section + "/" + key, 0, timestamp(e.getValue()),
                            CleanupAction.DELETE,
                            "orphaned model route/mapping without a retained model alias"),
                            "EVO_CONFIG_ENTRY", Map.of("section", section, "id", key));
                }
            }
        }
        return deletes;
    }

    private void planModelBoundary(Plan plan) {
        plan.add(new CleanupItem(CleanupCategory.EVO_MODEL_REGISTRATIONS,
                "enr-owned", "enr-model-registrations",
                "ENR runtime (not EVO-Code-owned)", 0, 0, CleanupAction.EXCLUDE,
                "EVO model ownership belongs to ENR; EVO-Code holds no local EVO model "
                        + "registrations"), null, Map.of());
        plan.add(new CleanupItem(CleanupCategory.EVO_MODEL_ARTIFACTS,
                "enr-owned", "enr-model-artifacts",
                "ENR model store (not EVO-Code-owned)", 0, 0, CleanupAction.EXCLUDE,
                "EVO model artifacts are owned and cleaned by ENR; EVO-Code never deletes "
                        + "Ollama, external or EVO model files"), null, Map.of());
    }

    // ------------------------------------------------------------ database plan

    private void planDatabase(Plan plan, boolean includeSessions, boolean includeChats,
            boolean includeProjects, boolean includeRepos, boolean includeCaches,
            boolean force) {
        List<SessionRow> sessions = querySessions();
        SessionExecutor executor = sessionExecutorSupplier.get();
        Set<String> activeSessionIds = new LinkedHashSet<>();
        Map<String, SessionRow> sessionById = new LinkedHashMap<>();
        Map<String, Boolean> workspaceHasActive = new HashMap<>();
        for (SessionRow session : sessions) {
            sessionById.put(session.id, session);
            // Active sessions are references that CLEAN removes too: cancel running work
            // before deletion (see cancelActiveSessions). They are no longer blockers.
            boolean executing = executor != null && executor.isExecuting(session.id);
            boolean runningState = "RUNNING".equalsIgnoreCase(session.state);
            boolean active = executing || runningState;
            if (active) {
                activeSessionIds.add(session.id);
                workspaceHasActive.put(session.workspaceId, true);
            } else {
                workspaceHasActive.putIfAbsent(session.workspaceId, false);
            }
        }

        List<WorkspaceRow> workspaces = queryWorkspaces();
        if (includeProjects) {
            for (WorkspaceRow workspace : workspaces) {
                boolean activeReference = workspaceHasActive.getOrDefault(workspace.id, false);
                plan.workspaceIdsToDelete.add(workspace.id);
                plan.add(new CleanupItem(CleanupCategory.PROJECTS, "workspaces",
                        workspace.id, dbFile + "#workspaces/" + workspace.id, 0,
                        parseTime(workspace.createdAt), CleanupAction.DELETE,
                        activeReference
                                ? "workspace registration referenced by an active session; "
                                        + "CLEAN removes the session/workspace registration "
                                        + "(root path and Git working tree are not deleted)"
                                : "obsolete project/workspace registration (root path and "
                                        + "Git working tree are not deleted)"),
                        "DB_PROJECT", Map.of());
            }
        }

        // Determine sessions to delete. CLEAN deletes sessions in scope even when they
        // are active/RUNNING, and deletes sessions belonging to workspaces removed by a
        // PROJECTS scope; only application metadata is removed, never source trees.
        for (SessionRow session : sessions) {
            boolean workspaceDeleted = includeProjects
                    && plan.workspaceIdsToDelete.contains(session.workspaceId);
            if (includeSessions || includeChats || workspaceDeleted) {
                plan.sessionIdsToDelete.add(session.id);
            }
        }
        plan.sessionHistoryCleanup = !plan.sessionIdsToDelete.isEmpty();
        if (includeSessions || includeChats || includeProjects) {
            for (SessionRow session : sessions) {
                boolean active = activeSessionIds.contains(session.id);
                boolean delete = plan.sessionIdsToDelete.contains(session.id);
                if (delete) {
                    plan.add(new CleanupItem(CleanupCategory.SESSIONS, "sessions",
                            session.id, dbFile + "#sessions/" + session.id, 0,
                            parseTime(session.updatedAt), CleanupAction.DELETE,
                            active
                                    ? "active session (" + session.state
                                            + ") — CLEAN cancels and removes metadata"
                                    : "obsolete saved session"),
                            "DB_SESSION", Map.of());
                }
            }
            planMessages(plan, sessionById, activeSessionIds, includeChats);
            planAttachments(plan, sessionById, activeSessionIds, includeChats);
            planSessionChildren(plan, sessionById, activeSessionIds, includeSessions,
                    includeChats);
            planCandidates(plan, sessionById, activeSessionIds, includeCaches);
        } else if (includeRepos) {
            // repositories only: no session-history queries
        }

        List<RepositoryRow> repos = queryRepositories();
        for (RepositoryRow repo : repos) {
            boolean workspaceActive = workspaceHasActive.getOrDefault(repo.workspaceId, false);
            boolean workspaceMissing = !sessionWorkspaceExists(workspaces, repo.workspaceId);
            boolean workspaceDeleted = plan.workspaceIdsToDelete.contains(repo.workspaceId);
            boolean inScope = includeRepos || (includeProjects && workspaceDeleted)
                    || workspaceMissing;
            if (!inScope) {
                continue;
            }
            plan.repositoryIdsToDelete.add(repo.id);
            plan.add(new CleanupItem(CleanupCategory.REPOSITORY_REGISTRATIONS,
                    "repositories", repo.id,
                    dbFile + "#repositories/" + repo.id + " (" + repo.localPath + ")",
                    0, parseTime(repo.addedAt), CleanupAction.DELETE,
                    workspaceActive
                            ? "repository registration of an active workspace; CLEAN removes "
                                    + "the registration metadata (actual working tree is never "
                                    + "deleted)"
                            : "obsolete repository registration metadata; actual working tree "
                                    + "is never deleted"),
                    "DB_REPOSITORY", Map.of());
        }
    }

    private void planMessages(Plan plan, Map<String, SessionRow> sessionById,
            Set<String> activeSessionIds, boolean includeChats) {
        for (MessageRow msg : queryMessages()) {
            boolean active = activeSessionIds.contains(msg.sessionId);
            boolean sessionMissing = !sessionById.containsKey(msg.sessionId);
            boolean sessionDeleted = plan.sessionIdsToDelete.contains(msg.sessionId);
            if (sessionDeleted || sessionMissing) {
                plan.add(new CleanupItem(CleanupCategory.CHATS, "messages", msg.id,
                        dbFile + "#messages/" + msg.id, 0, parseTime(msg.timestamp),
                        CleanupAction.DELETE,
                        sessionMissing ? "orphaned chat message (missing session)"
                                : active
                                        ? "chat history of an active session — CLEAN removes metadata"
                                        : "chat history of an obsolete session"),
                        "DB_MESSAGE", Map.of());
            }
        }
    }

    private void planAttachments(Plan plan, Map<String, SessionRow> sessionById,
            Set<String> activeSessionIds, boolean includeChats) {
        Set<String> referencedFiles = new HashSet<>();
        for (AttachmentRow att : queryAttachments()) {
            referencedFiles.add(normalizePathString(att.storagePath));
            boolean active = att.sessionId != null && activeSessionIds.contains(att.sessionId);
            boolean sessionMissing = att.sessionId == null
                    || !sessionById.containsKey(att.sessionId);
            boolean sessionDeleted = att.sessionId != null
                    && plan.sessionIdsToDelete.contains(att.sessionId);
            if (sessionDeleted || sessionMissing) {
                Path content = att.storagePath == null ? null : Path.of(att.storagePath);
                boolean owned = content != null && isWithin(attachmentsDir, content)
                        && !Files.isSymbolicLink(content);
                Map<String, String> params = new LinkedHashMap<>();
                params.put("file", owned ? content.toAbsolutePath().normalize().toString()
                        : "");
                plan.attachmentIdsToDelete.add(att.id);
                plan.add(new CleanupItem(CleanupCategory.CHATS, "attachments", att.id,
                        att.storagePath == null ? "db:attachments/" + att.id
                                : att.storagePath,
                        att.sizeBytes, parseTime(att.createdAt), CleanupAction.DELETE,
                        (sessionMissing ? "orphaned attachment metadata/content"
                                : active
                                        ? "attachment of an active session — CLEAN removes metadata"
                                        : "attachment of an obsolete session")
                                + (owned ? "" : "; external content path preserved")),
                        "DB_ATTACHMENT", params);
            }
        }
        // Orphan content files under the application-owned attachments directory.
        if (Files.isDirectory(attachmentsDir)) {
            try (var stream = Files.list(attachmentsDir)) {
                for (Path file : stream.filter(Files::isRegularFile).toList()) {
                    String normalized = normalizePathString(file.toAbsolutePath().toString());
                    if (referencedFiles.contains(normalized)) {
                        continue;
                    }
                    plan.add(new CleanupItem(CleanupCategory.CACHES,
                            "orphan_attachments", file.getFileName().toString(),
                            file.toString(), size(file), mtime(file),
                            CleanupAction.DELETE,
                            "orphaned attachment content file (no metadata reference)"),
                            "FILE_DELETE", Map.of("file", file.toString()));
                }
            } catch (IOException ignored) {
                // best effort listing
            }
        }
    }

    private void planSessionChildren(Plan plan, Map<String, SessionRow> sessionById,
            Set<String> activeSessionIds, boolean includeSessions, boolean includeChats) {
        List<ChildRow> children = new ArrayList<>();
        queryChildren("SELECT id, session_id, timestamp AS ts FROM events", "events", children);
        queryChildren("SELECT id, session_id, created_at AS ts FROM processes", "processes",
                children);
        queryChildren("SELECT e.id, p.session_id AS session_id, e.created_at AS ts "
                + "FROM strategies e LEFT JOIN processes p ON e.process_id = p.id",
                "strategies", children);
        queryChildren("SELECT d.id, COALESCE(d.session_id, p.session_id) AS session_id, "
                + "d.created_at AS ts FROM decisions d LEFT JOIN processes p "
                + "ON d.process_id = p.id", "decisions", children);
        queryChildren("SELECT id, session_id, created_at AS ts FROM experiences",
                "experiences", children);
        queryChildren("SELECT id, session_id, recorded_at AS ts FROM model_performance",
                "model_performance", children);
        for (ChildRow child : children) {
            boolean active = child.sessionId != null
                    && activeSessionIds.contains(child.sessionId);
            boolean sessionMissing = child.sessionId != null
                    && !sessionById.containsKey(child.sessionId);
            boolean sessionDeleted = child.sessionId != null
                    && plan.sessionIdsToDelete.contains(child.sessionId);
            boolean globalExperience = child.sessionId == null
                    && ("experiences".equals(child.table)
                    || "model_performance".equals(child.table));
            if (globalExperience) {
                if (includeSessions || includeChats) {
                    plan.add(new CleanupItem(CleanupCategory.SESSIONS,
                            "session_" + child.table, child.id,
                            dbFile + "#" + child.table + "/" + child.id, 0,
                            parseTime(child.timestamp), CleanupAction.RETAIN,
                            "global experience/performance record (not session history)"),
                            null, Map.of());
                }
            } else if (sessionDeleted || sessionMissing || child.sessionId == null) {
                plan.add(new CleanupItem(CleanupCategory.SESSIONS,
                        "session_" + child.table, child.id,
                        dbFile + "#" + child.table + "/" + child.id, 0,
                        parseTime(child.timestamp), CleanupAction.DELETE,
                        sessionMissing || child.sessionId == null
                                ? "orphaned session metadata (" + child.table + ")"
                                : active
                                        ? "metadata of an active session (" + child.table
                                                + ") — CLEAN removes metadata"
                                        : "session metadata of an obsolete session ("
                                                + child.table + ")"),
                        "DB_ORPHAN", Map.of());
            }
        }
    }

    private void planCandidates(Plan plan, Map<String, SessionRow> sessionById,
            Set<String> activeSessionIds, boolean includeCaches) {
        List<CandidateRow> candidates = queryCandidates();
        Set<String> referencedPaths = new HashSet<>();
        for (CandidateRow c : candidates) {
            Path dir = candidateDir(c);
            if (dir != null) {
                referencedPaths.add(normalizePathString(dir.toAbsolutePath().toString()));
            }
            boolean active = c.sessionId != null && activeSessionIds.contains(c.sessionId);
            boolean sessionMissing = c.sessionId == null
                    || !sessionById.containsKey(c.sessionId);
            boolean sessionDeleted = c.sessionId != null
                    && plan.sessionIdsToDelete.contains(c.sessionId);
            if (sessionDeleted || sessionMissing) {
                boolean ownedDir = dir != null && isWithin(candidatesDir, dir)
                        && !Files.isSymbolicLink(dir);
                Map<String, String> params = new LinkedHashMap<>();
                params.put("dir", ownedDir ? dir.toAbsolutePath().normalize().toString() : "");
                plan.add(new CleanupItem(CleanupCategory.CACHES, "candidate_worktrees",
                        c.id, dir == null ? "db:candidates/" + c.id : dir.toString(),
                        ownedDir ? directorySize(dir) : 0, parseTime(c.createdAt),
                        CleanupAction.DELETE,
                        (sessionMissing ? "orphaned candidate worktree metadata"
                                : active
                                        ? "candidate worktree of an active session — CLEAN removes metadata"
                                        : "candidate worktree of an obsolete session")
                                + (ownedDir ? "" : "; external path not deleted")),
                        ownedDir ? "DB_AND_DIR_DELETE" : "DB_CANDIDATE", params);
            }
        }
        // Unreferenced directories directly under the application-owned candidates root.
        if (Files.isDirectory(candidatesDir)) {
            try (var stream = Files.list(candidatesDir)) {
                for (Path child : stream.filter(Files::isDirectory).toList()) {
                    String normalized = normalizePathString(child.toAbsolutePath().toString());
                    if (referencedPaths.contains(normalized) || Files.isSymbolicLink(child)) {
                        continue;
                    }
                    plan.add(new CleanupItem(CleanupCategory.CACHES,
                            "candidate_worktrees", child.getFileName().toString(),
                            child.toString(), directorySize(child), mtime(child),
                            CleanupAction.DELETE,
                            "orphaned candidate worktree directory (no DB reference)"),
                            "DIR_DELETE", Map.of("dir", child.toString()));
                }
            } catch (IOException ignored) {
                // best effort listing
            }
        }
    }

    private void planConfigTempCaches(Plan plan) {
        Set<String> seen = new HashSet<>();
        for (CleanupItem existing : plan.items.stream().map(i -> i.item).toList()) {
            if (existing.category() == CleanupCategory.CACHES) {
                seen.add(existing.location());
            }
        }
        Path configDir = evoConfigDir();
        if (Files.isDirectory(configDir)) {
            try (var stream = Files.list(configDir)) {
                for (Path file : stream.filter(Files::isRegularFile).toList()) {
                    String name = file.getFileName().toString();
                    boolean corrupt = name.contains(".corrupt-");
                    boolean staleTemp = name.contains(".tmp-")
                            && System.currentTimeMillis() - mtime(file) > 60_000L;
                    if ((corrupt || staleTemp) && seen.add(file.toString())) {
                        plan.add(new CleanupItem(CleanupCategory.CACHES,
                                "config_temp", name, file.toString(), size(file),
                                mtime(file), CleanupAction.DELETE,
                                corrupt ? "corrupt configuration copy (orphaned)"
                                        : "stale temporary configuration file"),
                                "FILE_DELETE", Map.of("file", file.toString()));
                    }
                }
            } catch (IOException ignored) {
                // best effort listing
            }
        }
    }

    // ------------------------------------------------------------ execution

    private void executeSettings(Plan plan, List<ManifestRecord> extras) {
        // JSON file updates (agents/profiles/runtimes/harnesses)
        Map<Path, List<PlannedItem>> jsonUpdates = new LinkedHashMap<>();
        for (PlannedItem item : plan.items) {
            if (item.isDelete() && "JSON_FILE_UPDATE".equals(item.op)) {
                Path file = Path.of(item.params.get("file"));
                jsonUpdates.computeIfAbsent(file, k -> new ArrayList<>()).add(item);
            }
        }
        for (Map.Entry<Path, List<PlannedItem>> entry : jsonUpdates.entrySet()) {
            applyJsonUpdate(entry.getKey(), entry.getValue());
        }
        // Vault secret cleanup
        for (PlannedItem item : plan.items) {
            if (item.isDelete() && "VAULT_REMOVE".equals(item.op)) {
                String key = item.params.get("key");
                try {
                    if (configuration == null) {
                        throw new IllegalStateException("Configuration vault unavailable");
                    }
                    configuration.removeSecret(key);
                    item.result = "DELETED";
                } catch (Exception e) {
                    item.result = "FAILED";
                    item.failureReason = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                }
            }
        }
        // EVO-Code system configuration entries + backups
        List<PlannedItem> evoEntries = new ArrayList<>();
        List<PlannedItem> evoBackups = new ArrayList<>();
        for (PlannedItem item : plan.items) {
            if (!item.isDelete()) {
                continue;
            }
            if ("EVO_CONFIG_ENTRY".equals(item.op)) {
                evoEntries.add(item);
            } else if ("EVO_BACKUP_DELETE".equals(item.op)) {
                evoBackups.add(item);
            }
        }
        if (!evoEntries.isEmpty() || !evoBackups.isEmpty()) {
            executeEvoConfig(evoEntries, evoBackups, extras);
        }
    }

    private void applyJsonUpdate(Path file, List<PlannedItem> items) {
        ObjectNode root = readJsonObject(file);
        if (root == null) {
            root = mapper.createObjectNode();
        }
        Set<String> removed = new LinkedHashSet<>();
        try {
            Map<String, List<PlannedItem>> bySection = new LinkedHashMap<>();
            for (PlannedItem item : items) {
                bySection.computeIfAbsent(item.params.get("section") + "|"
                        + item.params.get("mode"), k -> new ArrayList<>()).add(item);
            }
            for (Map.Entry<String, List<PlannedItem>> group : bySection.entrySet()) {
                String[] key = group.getKey().split("\\|", 2);
                String section = key[0];
                String mode = key.length > 1 ? key[1] : "array";
                Set<String> ids = new LinkedHashSet<>();
                for (PlannedItem item : group.getValue()) {
                    ids.add(item.params.get("id"));
                }
                if ("object".equals(mode)) {
                    if (root.get(section) instanceof ObjectNode obj) {
                        for (String id : ids) {
                            if (obj.remove(id) != null) {
                                removed.add(id);
                            }
                        }
                    }
                } else {
                    if (root.get(section) instanceof ArrayNode arr) {
                        ArrayNode kept = mapper.createArrayNode();
                        int index = 0;
                        for (JsonNode node : arr) {
                            String id = entryId(node, index);
                            if (ids.contains(id)) {
                                removed.add(id);
                            } else {
                                kept.add(node);
                            }
                            index++;
                        }
                        root.set(section, kept);
                    }
                }
            }
            String name = file.getFileName().toString();
            if ("agents.json".equals(name) && root.has("defaultAgentId")
                    && removed.contains(root.get("defaultAgentId").asText())) {
                root.remove("defaultAgentId");
            } else if ("profiles.json".equals(name) && root.has("defaultProfileId")
                    && removed.contains(root.get("defaultProfileId").asText())) {
                root.remove("defaultProfileId");
            } else if ("runtimes.json".equals(name) && root.has("defaultRuntimeId")
                    && removed.contains(root.get("defaultRuntimeId").asText())) {
                JsonNode arr = root.get("runtimes");
                if (arr instanceof ArrayNode array && array.size() > 0) {
                    String fallbackId = entryId(array.get(0), 0);
                    if (!fallbackId.isBlank()) {
                        root.put("defaultRuntimeId", fallbackId);
                    } else {
                        root.remove("defaultRuntimeId");
                    }
                } else {
                    root.remove("defaultRuntimeId");
                }
            } else if ("harnesses.json".equals(name) && root.has("defaultHarnessId")
                    && removed.contains(root.get("defaultHarnessId").asText())) {
                root.remove("defaultHarnessId");
            }
            writeJsonAtomic(file, root);
            for (PlannedItem item : items) {
                item.result = "DELETED";
            }
            reloadRegistryFor(name);
        } catch (Exception e) {
            for (PlannedItem item : items) {
                item.result = "FAILED";
                item.failureReason = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
            }
        }
    }

    private void reloadRegistryFor(String fileName) {
        try {
            switch (fileName) {
                case "agents.json" -> {
                    AgentRegistry registry = agentSupplier.get();
                    if (registry != null) {
                        registry.reload();
                    }
                }
                case "profiles.json" -> {
                    ProfileRegistry registry = profileSupplier.get();
                    if (registry != null) {
                        registry.reload();
                    }
                }
                case "runtimes.json" -> {
                    RuntimeRegistry registry = runtimeSupplier.get();
                    if (registry != null) {
                        registry.reload();
                    }
                }
                case "harnesses.json" -> {
                    HarnessRegistry registry = harnessSupplier.get();
                    if (registry != null) {
                        registry.reload();
                    }
                }
                default -> {
                }
            }
        } catch (Exception e) {
            EvoCodeLog.warn("clean", "Failed to reload registry after CLEAN (" + fileName
                    + "): " + e.getMessage());
        }
    }

    private void executeEvoConfig(List<PlannedItem> entryItems,
            List<PlannedItem> backupItems, List<ManifestRecord> extras) {
        EvoCodeConfigurationService service = systemConfigService();
        Path configFile = service != null ? service.configFile()
                : evoConfigDir().resolve(EvoCodeConfigurationService.CONFIG_FILE_NAME);
        Path backupDir = service != null ? service.backupDirectory()
                : evoConfigDir().resolve(EvoCodeConfigurationService.BACKUP_DIR_NAME);
        if (!entryItems.isEmpty()) {
            try {
                ObjectNode proposed;
                if (service != null) {
                    proposed = service.configuration();
                } else {
                    proposed = readJsonObject(configFile);
                    if (proposed == null) {
                        throw new IllegalStateException("EVO-Code configuration file not found: "
                                + configFile);
                    }
                }
                for (PlannedItem item : entryItems) {
                    removeEvoConfigEntry(proposed, item.params.get("section"),
                            item.params.get("id"));
                }
                if (service != null) {
                    long revision = proposed.path("revision").asLong(1L);
                    ObjectNode response = service.save(proposed, revision);
                    if (!response.path("saved").asBoolean(false)) {
                        String reason = response.path("validation").toString();
                        if (reason.length() > 500) {
                            reason = reason.substring(0, 500);
                        }
                        throw new IllegalStateException("Configuration validation failed: "
                                + reason);
                    }
                } else {
                    long revision = proposed.path("revision").asLong(1L);
                    if (Files.isRegularFile(configFile)) {
                        Files.createDirectories(backupDir);
                        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
                                .withZone(ZoneOffset.UTC).format(Instant.now());
                        String backupName = "evo-code-config-" + stamp
                                + "-pre-clean-r" + revision + ".json";
                        Files.copy(configFile, backupDir.resolve(backupName),
                                StandardCopyOption.REPLACE_EXISTING);
                    }
                    proposed.put("revision", revision + 1L);
                    writeJsonAtomic(configFile, proposed);
                }
                for (PlannedItem item : entryItems) {
                    item.result = "DELETED";
                }
            } catch (Exception e) {
                for (PlannedItem item : entryItems) {
                    item.result = "FAILED";
                    item.failureReason = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                }
            }
        }
        // Re-evaluate backup retention against current files (a config save creates one
        // new pre-save backup, taking one of the 10 retention slots).
        List<Path> current = listBackups(backupDir);
        Set<String> keep = new HashSet<>();
        for (int i = 0; i < current.size() && i < SETTINGS_KEEP; i++) {
            keep.add(current.get(i).getFileName().toString());
        }
        Set<String> handled = new HashSet<>();
        for (PlannedItem item : backupItems) {
            String id = item.params.get("file");
            handled.add(id);
            Path file = backupDir.resolve(id).normalize();
            if (!file.startsWith(backupDir.toAbsolutePath().normalize())
                    || file.getFileName().toString().contains("..")) {
                item.result = "FAILED";
                item.failureReason = "invalid backup path";
                continue;
            }
            if (!Files.isRegularFile(file)) {
                item.result = "DELETED";
                continue;
            }
            if (keep.contains(id)) {
                item.result = "SKIPPED";
                item.failureReason = "retained (10 newest backups after config update)";
                continue;
            }
            try {
                deleteBackupFile(service, backupDir, file);
                item.result = "DELETED";
            } catch (Exception e) {
                item.result = "FAILED";
                item.failureReason = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
            }
        }
        // Any additional backups beyond the newest 10 that were not in the preview plan
        // (e.g. when a pre-save backup shifted the boundary) are deleted and recorded.
        for (Path file : current) {
            String name = file.getFileName().toString();
            if (keep.contains(name) || handled.contains(name)) {
                continue;
            }
            try {
                deleteBackupFile(service, backupDir, file);
                extras.add(new ManifestRecord(CleanupCategory.SETTINGS,
                        "evo-config:backups", name, file.toString(), size(file), mtime(file),
                        CleanupAction.DELETE, "DELETED", ""));
                handled.add(name);
            } catch (Exception e) {
                extras.add(new ManifestRecord(CleanupCategory.SETTINGS,
                        "evo-config:backups", name, file.toString(), size(file), mtime(file),
                        CleanupAction.DELETE, "FAILED",
                        e.getMessage() == null ? e.getClass().getSimpleName()
                                : e.getMessage()));
                handled.add(name);
            }
        }
    }

    private void deleteBackupFile(EvoCodeConfigurationService service, Path backupDir,
            Path file) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        if (!normalized.startsWith(backupDir.toAbsolutePath().normalize())) {
            throw new IOException("Backup path escapes backup directory");
        }
        if (Files.isSymbolicLink(normalized)) {
            throw new IOException("Refusing to delete backup symlink");
        }
        if (service != null) {
            service.deleteBackup(normalized.getFileName().toString());
        } else {
            Files.deleteIfExists(normalized);
        }
    }

    private void cancelActiveSessions(Plan plan) {
        SessionExecutor executor = sessionExecutorSupplier.get();
        if (executor == null || plan == null || plan.sessionIdsToDelete.isEmpty()) {
            return;
        }
        for (String sessionId : plan.sessionIdsToDelete) {
            try {
                executor.cancel(sessionId);
            } catch (RuntimeException ignored) {
                // best-effort cancellation before forced metadata deletion
            }
        }
        // Wait briefly for cancelled executions to finish their final durable writes so a
        // worker cannot write back session metadata after forced deletion.
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            boolean stillExecuting = false;
            for (String sessionId : plan.sessionIdsToDelete) {
                if (executor.isExecuting(sessionId)) {
                    stillExecuting = true;
                    break;
                }
            }
            if (!stillExecuting) {
                return;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void executeDatabase(Plan plan) {
        List<PlannedItem> dbItems = new ArrayList<>();
        for (PlannedItem item : plan.items) {
            if (item.isDelete() && item.op != null && item.op.startsWith("DB_")
                    && !"DB_AND_DIR_DELETE".equals(item.op)) {
                dbItems.add(item);
            } else if (item.isDelete() && "DB_AND_DIR_DELETE".equals(item.op)) {
                dbItems.add(item);
            }
        }
        if (dbItems.isEmpty() && plan.workspaceIdsToDelete.isEmpty()
                && plan.repositoryIdsToDelete.isEmpty()
                && plan.sessionIdsToDelete.isEmpty()
                && !plan.sessionHistoryCleanup) {
            return;
        }
        try {
            database.inTransaction(connection -> {
                // Delete sessions first; FK cascades remove messages/tool calls/agent runs/
                // change sets/reviews/... and candidate/attachment metadata.
                deleteIn(connection, "DELETE FROM sessions WHERE id IN ", plan.sessionIdsToDelete);
                deleteIn(connection, "DELETE FROM attachments WHERE id IN ",
                        plan.attachmentIdsToDelete);
                if (plan.sessionHistoryCleanup) {
                    exec(connection, "DELETE FROM events WHERE session_id IS NULL OR "
                            + "session_id NOT IN (SELECT id FROM sessions)");
                    exec(connection, "DELETE FROM messages WHERE session_id NOT IN "
                            + "(SELECT id FROM sessions)");
                    exec(connection, "DELETE FROM processes WHERE session_id IS NULL OR "
                            + "session_id NOT IN (SELECT id FROM sessions)");
                    exec(connection, "DELETE FROM strategies WHERE process_id NOT IN "
                            + "(SELECT id FROM processes)");
                    exec(connection, "DELETE FROM decisions WHERE "
                            + "(session_id IS NOT NULL AND session_id NOT IN "
                            + "(SELECT id FROM sessions)) OR process_id IS NULL "
                            + "OR process_id NOT IN (SELECT id FROM processes)");
                    exec(connection, "DELETE FROM experiences WHERE session_id IS NOT NULL "
                            + "AND session_id NOT IN (SELECT id FROM sessions)");
                    exec(connection, "DELETE FROM model_performance WHERE session_id "
                            + "IS NOT NULL AND session_id NOT IN (SELECT id FROM sessions)");
                    exec(connection, "DELETE FROM candidates WHERE session_id IS NULL "
                            + "OR session_id NOT IN (SELECT id FROM sessions)");
                    exec(connection, "DELETE FROM attachments WHERE session_id IS NULL "
                            + "OR session_id NOT IN (SELECT id FROM sessions)");
                }
                deleteIn(connection, "DELETE FROM repositories WHERE id IN ",
                        plan.repositoryIdsToDelete);
                exec(connection, "DELETE FROM repositories WHERE workspace_id NOT IN "
                        + "(SELECT id FROM workspaces)");
                deleteIn(connection, "DELETE FROM workspaces WHERE id IN ",
                        plan.workspaceIdsToDelete);
            });
            for (PlannedItem item : dbItems) {
                if (!"DB_ATTACHMENT".equals(item.op)
                        && !"DB_AND_DIR_DELETE".equals(item.op)) {
                    item.result = "DELETED";
                }
            }
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName()
                    : e.getMessage();
            for (PlannedItem item : dbItems) {
                item.result = "FAILED";
                item.failureReason = "database cleanup failed: " + reason;
            }
            return; // never delete DB-owned files/dirs if the database transaction failed
        }
        // Attachment content files after DB commit.
        for (PlannedItem item : plan.items) {
            if (item.isDelete() && "DB_ATTACHMENT".equals(item.op)) {
                String fileStr = item.params.getOrDefault("file", "");
                if (fileStr.isBlank()) {
                    item.result = "DELETED";
                    continue;
                }
                try {
                    deleteFileSafe(Path.of(fileStr), attachmentsDir);
                    item.result = "DELETED";
                } catch (Exception e) {
                    item.result = "FAILED";
                    item.failureReason = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                }
            }
        }
        // Candidate worktree directories after DB commit.
        for (PlannedItem item : plan.items) {
            if (item.isDelete() && ("DB_AND_DIR_DELETE".equals(item.op)
                    || "DB_CANDIDATE".equals(item.op))) {
                String dirStr = item.params.getOrDefault("dir", "");
                if (dirStr.isBlank()) {
                    item.result = "DELETED";
                    continue;
                }
                try {
                    deleteDirSafe(Path.of(dirStr), candidatesDir);
                    item.result = "DELETED";
                } catch (Exception e) {
                    item.result = "FAILED";
                    item.failureReason = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                }
            }
        }
    }

    private void executeFileOperations(Plan plan) {
        for (PlannedItem item : plan.items) {
            if (!item.isDelete()) {
                continue;
            }
            if ("FILE_DELETE".equals(item.op)) {
                String file = item.params.get("file");
                try {
                    if (file == null) {
                        throw new IOException("Missing file path");
                    }
                    Path path = Path.of(file).toAbsolutePath().normalize();
                    if (path.startsWith(candidatesDir)) {
                        deleteDirSafe(path, candidatesDir);
                    } else if (path.startsWith(attachmentsDir)) {
                        deleteFileSafe(path, attachmentsDir);
                    } else if (path.startsWith(evoConfigDir())) {
                        deleteFileSafe(path, evoConfigDir());
                    } else {
                        deleteFileSafe(path, dataDir);
                    }
                    item.result = "DELETED";
                } catch (Exception e) {
                    item.result = "FAILED";
                    item.failureReason = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                }
            } else if ("DIR_DELETE".equals(item.op)) {
                String dir = item.params.get("dir");
                try {
                    if (dir == null) {
                        throw new IOException("Missing directory path");
                    }
                    deleteDirSafe(Path.of(dir), candidatesDir);
                    item.result = "DELETED";
                } catch (Exception e) {
                    item.result = "FAILED";
                    item.failureReason = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                }
            } else if (item.op != null && (item.op.startsWith("DB_")
                    || item.op.equals("JSON_FILE_UPDATE") || item.op.equals("VAULT_REMOVE")
                    || item.op.equals("EVO_CONFIG_ENTRY")
                    || item.op.equals("EVO_BACKUP_DELETE"))) {
                if ("PENDING".equals(item.result)) {
                    item.result = "DELETED";
                }
            } else if ("PENDING".equals(item.result)) {
                item.result = "FAILED";
                item.failureReason = "unsupported cleanup operation";
            }
        }
    }

    private static boolean isActiveState(String state) {
        try {
            return SessionState.valueOf(state).isActive();
        } catch (Exception e) {
            return false;
        }
    }

    private static void exec(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void deleteIn(Connection connection, String prefix, Set<String> ids)
            throws Exception {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        try (PreparedStatement statement = connection.prepareStatement(prefix + "("
                + placeholders + ")")) {
            int i = 1;
            for (String id : ids) {
                statement.setString(i++, id);
            }
            statement.executeUpdate();
        }
    }

    // ------------------------------------------------------------ DB queries

    private record SessionRow(String id, String workspaceId, String state, String updatedAt) {
    }

    private record WorkspaceRow(String id, String name, String rootPath, String createdAt) {
    }

    private record RepositoryRow(String id, String workspaceId, String name,
            String localPath, String addedAt) {
    }

    private record MessageRow(String id, String sessionId, String timestamp) {
    }

    private record AttachmentRow(String id, String sessionId, String storagePath,
            long sizeBytes, String createdAt) {
    }

    private record ChildRow(String table, String id, String sessionId, String timestamp) {
    }

    private record CandidateRow(String id, String sessionId, String worktreeRoot,
            String createdAt) {
    }

    private void ensureSchema() {
        if (schemaEnsured) {
            return;
        }
        synchronized (this) {
            if (schemaEnsured) {
                return;
            }
            try {
                Files.createDirectories(dataDir);
                new SchemaMigrationService(database).migrate();
                schemaEnsured = true;
            } catch (Exception e) {
                throw new IllegalStateException("Cannot initialize EVO-Code database for "
                        + "CLEAN: " + e.getMessage(), e);
            }
        }
    }

    private List<SessionRow> querySessions() {
        return database.query(connection -> {
            List<SessionRow> rows = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id, workspace_id, state, updated_at FROM sessions")) {
                while (rs.next()) {
                    rows.add(new SessionRow(rs.getString(1), rs.getString(2),
                            rs.getString(3), rs.getString(4)));
                }
            }
            return rows;
        });
    }

    private List<WorkspaceRow> queryWorkspaces() {
        return database.query(connection -> {
            List<WorkspaceRow> rows = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id, name, root_path, created_at FROM workspaces")) {
                while (rs.next()) {
                    rows.add(new WorkspaceRow(rs.getString(1), rs.getString(2),
                            rs.getString(3), rs.getString(4)));
                }
            }
            return rows;
        });
    }

    private List<RepositoryRow> queryRepositories() {
        return database.query(connection -> {
            List<RepositoryRow> rows = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id, workspace_id, name, local_path, added_at "
                                 + "FROM repositories")) {
                while (rs.next()) {
                    rows.add(new RepositoryRow(rs.getString(1), rs.getString(2),
                            rs.getString(3), rs.getString(4), rs.getString(5)));
                }
            }
            return rows;
        });
    }

    private List<MessageRow> queryMessages() {
        return database.query(connection -> {
            List<MessageRow> rows = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id, session_id, timestamp FROM messages")) {
                while (rs.next()) {
                    rows.add(new MessageRow(rs.getString(1), rs.getString(2),
                            rs.getString(3)));
                }
            }
            return rows;
        });
    }

    private List<AttachmentRow> queryAttachments() {
        return database.query(connection -> {
            List<AttachmentRow> rows = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id, session_id, storage_path, size_bytes, created_at "
                                 + "FROM attachments")) {
                while (rs.next()) {
                    rows.add(new AttachmentRow(rs.getString(1), rs.getString(2),
                            rs.getString(3), rs.getLong(4), rs.getString(5)));
                }
            }
            return rows;
        });
    }

    private List<CandidateRow> queryCandidates() {
        return database.query(connection -> {
            List<CandidateRow> rows = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id, session_id, worktree_root, created_at "
                                 + "FROM candidates")) {
                while (rs.next()) {
                    rows.add(new CandidateRow(rs.getString(1), rs.getString(2),
                            rs.getString(3), rs.getString(4)));
                }
            }
            return rows;
        });
    }

    private void queryChildren(String sql, String table, List<ChildRow> out) {
        List<ChildRow> rows = database.query(connection -> {
            List<ChildRow> result = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    result.add(new ChildRow(table, rs.getString(1), rs.getString(2),
                            rs.getString(3)));
                }
            }
            return result;
        });
        out.addAll(rows);
    }

    // ------------------------------------------------------------ manifest I/O

    private static final class ManifestRecord {
        final CleanupCategory category;
        final String subCategory;
        final String id;
        final String location;
        final long sizeBytes;
        final long updatedAtMillis;
        final CleanupAction action;
        final String result;
        final String failureReason;

        ManifestRecord(CleanupCategory category, String subCategory, String id,
                String location, long sizeBytes, long updatedAtMillis,
                CleanupAction action, String result, String failureReason) {
            this.category = category;
            this.subCategory = subCategory;
            this.id = id;
            this.location = location;
            this.sizeBytes = sizeBytes;
            this.updatedAtMillis = updatedAtMillis;
            this.action = action;
            this.result = result;
            this.failureReason = failureReason;
        }
    }

    private static ManifestRecord recordOf(PlannedItem item, String result, String reason) {
        CleanupItem i = item.item;
        return new ManifestRecord(i.category(), i.subCategory(), i.id(), i.location(),
                i.sizeBytes(), i.updatedAtMillis(), i.action(), result, reason);
    }

    private void writeManifest(String operationId, CleanupScope scope, String planHash,
            Instant generatedAt, List<ManifestRecord> records, String status,
            Map<String, Object> verification) throws IOException {
        Files.createDirectories(manifestDir);
        ObjectNode root = mapper.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("application", APPLICATION);
        root.put("operationId", operationId);
        root.put("timestamp", Instant.now().toString());
        root.put("generatedAt", generatedAt.toString());
        root.put("scope", scope.name());
        root.put("status", status);
        root.put("settingsRetention", SETTINGS_KEEP);
        root.put("planHash", planHash);
        ArrayNode entries = root.putArray("entries");
        for (ManifestRecord record : records) {
            ObjectNode entry = entries.addObject();
            entry.put("category", record.category.name());
            entry.put("objectCategory", record.category.name());
            entry.put("subCategory", record.subCategory == null ? "" : record.subCategory);
            entry.put("objectId", record.id);
            entry.put("id", record.id);
            entry.put("originalStorageLocation", record.location == null ? "" : record.location);
            entry.put("location", record.location == null ? "" : record.location);
            entry.put("sizeBytes", record.sizeBytes);
            entry.put("updatedAtMillis", record.updatedAtMillis);
            entry.put("action", record.action.name());
            entry.put("result", record.result);
            entry.put("failureReason", record.failureReason == null ? "" : record.failureReason);
        }
        ObjectNode verify = root.putObject("verification");
        for (Map.Entry<String, Object> e : verification.entrySet()) {
            Object value = e.getValue();
            if (value instanceof Boolean b) {
                verify.put(e.getKey(), b);
            } else if (value instanceof Number n) {
                verify.put(e.getKey(), n.longValue());
            } else if (value instanceof List<?> list) {
                ArrayNode arr = verify.putArray(e.getKey());
                for (Object item : list) {
                    arr.add(String.valueOf(item));
                }
            } else {
                verify.put(e.getKey(), value == null ? "" : String.valueOf(value));
            }
        }
        Path file = manifestPath(operationId);
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(root), StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private CleanupExecutionResult resultFromManifest(String operationId, Path manifest,
            JsonNode root) {
        List<CleanupItemResult> results = new ArrayList<>();
        JsonNode entries = root.path("entries");
        if (entries.isArray()) {
            for (JsonNode entry : entries) {
                CleanupCategory category;
                try {
                    category = CleanupCategory.valueOf(entry.path("category").asText());
                } catch (Exception e) {
                    continue;
                }
                CleanupAction action;
                try {
                    action = CleanupAction.valueOf(entry.path("action").asText());
                } catch (Exception e) {
                    action = CleanupAction.RETAIN;
                }
                results.add(new CleanupItemResult(category,
                        entry.path("subCategory").asText(""),
                        entry.path("objectId").asText(entry.path("id").asText("")),
                        entry.path("originalStorageLocation").asText(""),
                        action, entry.path("result").asText(""),
                        entry.path("failureReason").asText("")));
            }
        }
        return new CleanupExecutionResult(operationId, APPLICATION, Instant.now(),
                root.path("status").asText("COMPLETED"), manifest.toAbsolutePath().toString(),
                results);
    }

    private Path manifestPath(String operationId) {
        return manifestDir.resolve(operationId + ".json");
    }

    // ------------------------------------------------------------ helpers

    private EvoCodeConfigurationService systemConfigService() {
        try {
            return systemConfigSupplier.get();
        } catch (Exception e) {
            return null;
        }
    }

    private Path evoConfigDir() {
        EvoCodeConfigurationService service = systemConfigService();
        if (service != null) {
            return service.configDirectory();
        }
        String override = System.getProperty("evo.code.config.dir");
        if (override != null && !override.isBlank()) {
            return Path.of(override.trim()).toAbsolutePath().normalize();
        }
        return dataDir.resolve("evo-code").resolve("config");
    }

    private JsonNode readJson(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            return mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private ObjectNode readJsonObject(Path file) {
        JsonNode node = readJson(file);
        return node != null && node.isObject() ? (ObjectNode) node.deepCopy() : null;
    }

    private void writeJsonAtomic(Path file, JsonNode node) throws IOException {
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Path temp = file.resolveSibling(file.getFileName() + ".tmp-" + System.nanoTime());
        Files.writeString(temp, mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(node), StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private List<Path> listBackups(Path backupDir) {
        if (!Files.isDirectory(backupDir)) {
            return List.of();
        }
        try (var stream = Files.list(backupDir)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString())
                            .reversed())
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static void removeEvoConfigEntry(ObjectNode root, String section, String id) {
        if (section == null || id == null) {
            return;
        }
        if (section.startsWith("models.")) {
            JsonNode modelsNode = root.get("models");
            if (!(modelsNode instanceof ObjectNode models)) {
                return;
            }
            String sub = section.substring("models.".length());
            if (models.get(sub) instanceof ObjectNode target) {
                target.remove(id);
            }
            if ("aliases".equals(sub)) {
                if (models.get("modelToProvider") instanceof ObjectNode mtp) {
                    mtp.remove(id);
                }
                if (models.get("routes") instanceof ObjectNode routes) {
                    routes.remove(id);
                    for (Iterator<JsonNode> it = routes.elements(); it.hasNext(); ) {
                        JsonNode route = it.next();
                        if (route instanceof ObjectNode routeObj
                                && routeObj.get("fallbackModels") instanceof ArrayNode fb) {
                            for (int i = fb.size() - 1; i >= 0; i--) {
                                if (id.equals(fb.get(i).asText())) {
                                    fb.remove(i);
                                }
                            }
                        }
                    }
                }
            }
        } else if (root.get(section) instanceof ObjectNode target) {
            target.remove(id);
        }
    }

    private static String entryId(JsonNode node, int index) {
        if (node != null && node.isObject()) {
            String id = node.path("id").asText("");
            if (!id.isBlank()) {
                return id;
            }
            String name = node.path("name").asText("");
            if (!name.isBlank()) {
                return name;
            }
        }
        return "entry-" + index;
    }

    private static long timestamp(JsonNode node) {
        if (node == null || !node.isObject()) {
            return 0L;
        }
        long value = parseTime(node.get("updatedAt"));
        if (value <= 0) {
            value = parseTime(node.get("updated_at"));
        }
        if (value <= 0) {
            value = parseTime(node.get("createdAt"));
        }
        if (value <= 0) {
            value = parseTime(node.get("created_at"));
        }
        return Math.max(0L, value);
    }

    private static long parseTime(JsonNode node) {
        if (node == null || node.isNull()) {
            return 0L;
        }
        if (node.isNumber()) {
            return Math.max(0L, node.asLong());
        }
        return parseTime(node.asText(""));
    }

    private static long parseTime(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        String text = value.trim();
        try {
            return Instant.parse(text).toEpochMilli();
        } catch (Exception ignored) {
            // try offset/local/epoch forms
        }
        try {
            return OffsetDateTime.parse(text).toInstant().toEpochMilli();
        } catch (Exception ignored) {
            // try other forms
        }
        try {
            return Long.parseLong(text);
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private static long size(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.size(file) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long mtime(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long directorySize(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return 0L;
        }
        try (var stream = Files.walk(dir)) {
            long total = 0L;
            for (Path p : stream.toList()) {
                if (Files.isRegularFile(p) && !Files.isSymbolicLink(p)) {
                    total += Files.size(p);
                }
            }
            return total;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static boolean isWithin(Path root, Path target) {
        if (root == null || target == null) {
            return false;
        }
        Path r = root.toAbsolutePath().normalize();
        Path t = target.toAbsolutePath().normalize();
        return t.startsWith(r) && !t.equals(r);
    }

    private static String normalizePathString(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        try {
            return Path.of(path).toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            return path;
        }
    }

    private static void deleteFileSafe(Path file, Path root) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        Path boundary = root.toAbsolutePath().normalize();
        if (!normalized.startsWith(boundary)) {
            throw new IOException("Refusing to delete path outside application-owned root: "
                    + normalized);
        }
        if (Files.isSymbolicLink(normalized)) {
            throw new IOException("Refusing to delete symbolic link: " + normalized);
        }
        if (Files.isDirectory(normalized)) {
            throw new IOException("Expected a regular file: " + normalized);
        }
        Files.deleteIfExists(normalized);
    }

    private static void deleteDirSafe(Path dir, Path root) throws IOException {
        Path normalized = dir.toAbsolutePath().normalize();
        Path boundary = root.toAbsolutePath().normalize();
        if (!normalized.startsWith(boundary) || normalized.equals(boundary)) {
            throw new IOException("Refusing to delete directory outside owned root: "
                    + normalized);
        }
        if (Files.isSymbolicLink(normalized)) {
            throw new IOException("Refusing to delete symbolic link: " + normalized);
        }
        if (!Files.exists(normalized)) {
            return;
        }
        try (var walk = Files.walk(normalized)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                if (!path.toAbsolutePath().normalize().startsWith(boundary)) {
                    throw new IOException("Path escapes owned root: " + path);
                }
                Files.deleteIfExists(path);
            }
        }
    }

    private Path candidateDir(CandidateRow row) {
        if (row.worktreeRoot != null && !row.worktreeRoot.isBlank()) {
            return Path.of(row.worktreeRoot).toAbsolutePath().normalize();
        }
        return candidatesDir.resolve(row.id).toAbsolutePath().normalize();
    }

    private static boolean sessionWorkspaceExists(List<WorkspaceRow> workspaces, String id) {
        for (WorkspaceRow workspace : workspaces) {
            if (workspace.id.equals(id)) {
                return true;
            }
        }
        return false;
    }
}
