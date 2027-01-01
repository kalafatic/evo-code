package eu.kalafatic.evocode.harness.context;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ToolSchema;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;

import java.util.ArrayList;
import java.util.List;

/**
 * Context engine: bounded, relevance-aware context construction for agent runs.
 *
 * <p>Context includes the task, the available tool catalog, a per-repository state
 * summary (branch, cleanliness, changed files) and the conversation history. Repository
 * contents are never dumped wholesale; tools provide on-demand access.</p>
 */
public final class ContextEngine {

    private static final int MAX_HISTORY_MESSAGES = 40;
    private static final int MAX_HISTORY_TOKENS = 2000;
    private static final int CHARS_PER_TOKEN = 4;
    private static final int MESSAGE_OVERHEAD_TOKENS = 4;
    private static final int MIN_MESSAGE_TOKENS = 32;
    private static final int DEFAULT_CONTEXT_WINDOW = 8192;

    private final RepositoryOperations repositoryOperations;

    /**
     * Context budget for one model. Prompt budget reserves space for output plus a small
     * safety margin so an estimator approximation cannot overflow a strict runtime context
     * window. This is an estimation policy; provider-reported token usage is tracked
     * separately when available.
     */
    public record ContextBudget(int contextWindowTokens, int maxOutputTokens,
                                int maxPromptTokens) {
        public static ContextBudget forModel(long modelContextWindowTokens,
                                             int requestedOutputTokens) {
            int window = modelContextWindowTokens > 0
                    ? (int) Math.min(Integer.MAX_VALUE, modelContextWindowTokens)
                    : DEFAULT_CONTEXT_WINDOW;
            int desiredOutput = requestedOutputTokens > 0 ? requestedOutputTokens : 4096;
            int maxOutput = Math.max(256, Math.min(desiredOutput, Math.max(256, window / 4)));
            int margin = Math.max(128, window / 16);
            int maxPrompt = Math.max(512, window - maxOutput - margin);
            return new ContextBudget(window, maxOutput, maxPrompt);
        }
    }

    /** Result of fitting a conversation into a prompt-token budget. */
    public record ContextFit(List<ChatMessage> messages, int estimatedTokens,
                             int droppedMessages, int truncatedMessages) {
    }

    /**
     * Calibrated token accounting. Starts from the conservative 4-chars/token estimate and
     * updates a safety factor from provider-reported prompt token counts. Provider usage
     * is only trusted when it is a realistic positive count; the factor is conservative
     * (+3% margin) and bounded. A factor can be persisted per session/provider/model so
     * context budgeting becomes provider-aware without introducing a tokenizer runtime.
     */
    public static final class Accounting {
        public static final double MIN_FACTOR = 0.5;
        public static final double MAX_FACTOR = 4.0;
        private double factor;
        private int samples;
        private int lastActual;
        private int lastEstimated;

        public Accounting() {
            this(1.0);
        }

        public Accounting(double initialFactor) {
            this.factor = clampFactor(initialFactor);
        }

        public double safetyFactor() {
            return factor;
        }

        public int samples() {
            return samples;
        }

        public int lastActualPromptTokens() {
            return lastActual;
        }

        public int lastEstimatedPromptTokens() {
            return lastEstimated;
        }

        /** Records provider-reported prompt tokens vs our estimate; adapts the factor. */
        public void recordProviderUsage(int actualPromptTokens, int estimatedPromptTokens) {
            if (actualPromptTokens < 32 || estimatedPromptTokens < 16) {
                return; // ignore zero/synthetic tiny counts (e.g. test doubles)
            }
            double ratio = (double) actualPromptTokens / (double) estimatedPromptTokens;
            double observed = clampFactor(ratio * 1.03);
            if (samples == 0) {
                factor = observed;
            } else {
                // conservative exponential smoothing; never drop below 1.03x actual ratio
                factor = clampFactor(Math.max(observed, factor * 0.6 + observed * 0.4));
            }
            samples++;
            lastActual = actualPromptTokens;
            lastEstimated = estimatedPromptTokens;
        }

        private static double clampFactor(double value) {
            if (Double.isNaN(value) || Double.isInfinite(value) || value <= 0) {
                return 1.0;
            }
            return Math.max(MIN_FACTOR, Math.min(MAX_FACTOR, value));
        }
    }

    /** Approximate token count for a string (conservative 4-chars/token heuristic). */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (text.length() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
    }

    /** Approximate token count for one chat message including tool call arguments. */
    public static int estimateTokens(ChatMessage message) {
        if (message == null) {
            return 0;
        }
        int tokens = estimateTokens(message.content()) + MESSAGE_OVERHEAD_TOKENS;
        if (message.hasToolCalls()) {
            for (var call : message.toolCalls()) {
                tokens += estimateTokens(call.argumentsJson()) + 8;
            }
        }
        tokens += message.images().size() * 256;
        return tokens;
    }

    /** Calibrated estimate for a string using provider feedback when available. */
    public static int estimateTokens(String text, Accounting accounting) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        if (accounting == null || Math.abs(accounting.safetyFactor() - 1.0) < 0.0001) {
            return estimateTokens(text);
        }
        int base = (text.length() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
        return Math.max(1, (int) Math.ceil(base * accounting.safetyFactor()));
    }

    /** Calibrated estimate for one chat message including tool call arguments and images. */
    public static int estimateTokens(ChatMessage message, Accounting accounting) {
        if (message == null) {
            return 0;
        }
        int tokens = estimateTokens(message.content(), accounting)
                + Math.max(MESSAGE_OVERHEAD_TOKENS,
                        (int) Math.ceil(MESSAGE_OVERHEAD_TOKENS
                                * (accounting == null ? 1.0 : accounting.safetyFactor())));
        if (message.hasToolCalls()) {
            for (var call : message.toolCalls()) {
                tokens += estimateTokens(call.argumentsJson(), accounting) + 8;
            }
        }
        tokens += (int) Math.ceil(message.images().size() * 256
                * (accounting == null ? 1.0 : accounting.safetyFactor()));
        return tokens;
    }

    /** Estimated tokens for the native tool schemas sent alongside the prompt. */
    public static int estimateToolSchemas(List<ToolSchema> schemas, Accounting accounting) {
        if (schemas == null || schemas.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (ToolSchema schema : schemas) {
            if (schema == null) {
                continue;
            }
            total += 12 + estimateTokens(schema.name(), accounting)
                    + estimateTokens(schema.description(), accounting)
                    + estimateTokens(schema.parametersJson(), accounting);
        }
        return total;
    }

    /**
     * Truncates text to at most {@code maxTokens} estimated tokens, preserving a head and
     * tail with an explicit marker. Returns the input unchanged when it already fits.
     */
    public String truncateToTokens(String text, int maxTokens) {
        if (text == null || maxTokens <= 0) {
            return text == null ? "" : "";
        }
        if (estimateTokens(text) <= maxTokens) {
            return text;
        }
        int maxChars = Math.max(32, maxTokens * CHARS_PER_TOKEN - 32);
        if (text.length() <= maxChars) {
            return text;
        }
        String marker = "\n...[truncated " + (text.length() - maxChars)
                + " chars for context budget]...\n";
        int available = Math.max(16, maxChars - marker.length());
        int head = Math.max(8, available / 2);
        int tail = Math.max(8, available - head);
        return text.substring(0, Math.min(head, text.length())) + marker
                + text.substring(Math.max(0, text.length() - tail));
    }

    /** Calibrated variant of {@link #truncateToTokens(String, int)}. */
    public String truncateToTokens(String text, int maxTokens, Accounting accounting) {
        if (accounting == null || Math.abs(accounting.safetyFactor() - 1.0) < 0.0001) {
            return truncateToTokens(text, maxTokens);
        }
        if (text == null || maxTokens <= 0) {
            return text == null ? "" : "";
        }
        if (estimateTokens(text, accounting) <= maxTokens) {
            return text;
        }
        double factor = accounting.safetyFactor();
        int baseTokens = Math.max(16, (int) Math.floor(maxTokens / factor));
        int maxChars = Math.max(32, baseTokens * CHARS_PER_TOKEN - 32);
        if (text.length() <= maxChars) {
            return text;
        }
        String marker = "\n...[truncated " + (text.length() - maxChars)
                + " chars for context budget]...\n";
        int available = Math.max(16, maxChars - marker.length());
        int head = Math.max(8, available / 2);
        int tail = Math.max(8, available - head);
        return text.substring(0, Math.min(head, text.length())) + marker
                + text.substring(Math.max(0, text.length() - tail));
    }

    /**
     * Fits a message list into the prompt-token budget. The primary system prompt and the
     * first task message are always preserved (truncated only if they alone exceed the
     * budget); newest messages are kept first and oversized recent messages are truncated
     * with explicit markers. Older messages are dropped only when the budget requires it.
     */
    public ContextFit fitToBudget(List<ChatMessage> messages, int maxPromptTokens) {
        return fitToBudget(messages, maxPromptTokens, null);
    }

    /** Calibrated fit-to-budget variant used by the agent loop. */
    public ContextFit fitToBudget(List<ChatMessage> messages, int maxPromptTokens,
                                  Accounting accounting) {
        if (messages == null || messages.isEmpty()) {
            return new ContextFit(List.of(), 0, 0, 0);
        }
        int budget = Math.max(256, maxPromptTokens);
        Selection selection = select(messages, budget, accounting);
        return new ContextFit(resultMessages(messages, selection.selected()),
                selection.estimatedTokens(), selection.droppedIndices().size(),
                selection.truncatedMessages());
    }

    /**
     * Context-preserving compaction used by the agent loop. Unlike raw truncation it keeps
     * primary instructions + user task + newest messages, preserves complete native
     * tool-call/tool-result exchanges (never orphaning a call id or dropping the latest
     * result to make room for older context), and folds older dropped messages into a
     * bounded structured checkpoint (explicit marker, file paths/commands/evidence snippets
     * retained) instead of silently deleting all prior context.
     */
    public ContextFit compactToBudget(List<ChatMessage> messages, int maxPromptTokens,
                                      Accounting accounting) {
        if (messages == null || messages.isEmpty()) {
            return new ContextFit(List.of(), 0, 0, 0);
        }
        int fullBudget = Math.max(256, maxPromptTokens);
        int total = messages.stream()
                .mapToInt(m -> estimateTokens(m, accounting)).sum();
        if (total <= fullBudget) {
            return new ContextFit(List.copyOf(messages), total, 0, 0);
        }
        // Reserve a bounded checkpoint budget up front so dropped history is summarized
        // instead of silently disappearing when the remaining window is tiny.
        int checkpointReserve = Math.max(48, Math.min(512, fullBudget / 6));
        int selectionBudget = Math.max(128, fullBudget - checkpointReserve);
        Selection selection = select(messages, selectionBudget, accounting);
        List<ChatMessage> fitMessages = resultMessages(messages, selection.selected());
        if (selection.droppedIndices().isEmpty()) {
            return new ContextFit(fitMessages, selection.estimatedTokens(), 0,
                    selection.truncatedMessages());
        }
        List<Integer> droppedIndices = selection.droppedIndices();
        int remaining = Math.max(0, fullBudget - selection.estimatedTokens());
        int checkpointBudget = Math.min(remaining,
                Math.max(48, Math.min(512, fullBudget / 6)));
        if (checkpointBudget < 32) {
            return new ContextFit(fitMessages, selection.estimatedTokens(),
                    droppedIndices.size(), selection.truncatedMessages());
        }
        StringBuilder summary = new StringBuilder("[Context checkpoint] ")
                .append(droppedIndices.size())
                .append(" older message(s) compacted to preserve task state; ")
                .append("explicit evidence snippets follow:\n");
        int limit = Math.min(droppedIndices.size(), 12);
        // Prefer the most recent dropped messages, preserving important paths/commands.
        for (int i = droppedIndices.size() - limit; i < droppedIndices.size(); i++) {
            ChatMessage d = messages.get(droppedIndices.get(i));
            String text = d.content() == null ? "" : d.content().replaceAll("\\s+", " ").strip();
            if (text.length() > 220) {
                text = text.substring(0, 200) + "…" + text.substring(text.length() - 16);
            }
            summary.append("- ").append(d.role()).append(": ").append(text).append('\n');
        }
        ChatMessage checkpoint = ChatMessage.system(summary.toString());
        int checkpointTokens = estimateTokens(checkpoint, accounting);
        if (checkpointTokens > checkpointBudget) {
            checkpoint = ChatMessage.system(truncateToTokens(summary.toString(),
                    Math.max(24, checkpointBudget), accounting));
            checkpointTokens = estimateTokens(checkpoint, accounting);
        }
        if (checkpointTokens > remaining) {
            return new ContextFit(fitMessages, selection.estimatedTokens(),
                    droppedIndices.size(), selection.truncatedMessages());
        }
        List<ChatMessage> result = new ArrayList<>(fitMessages);
        // Place the checkpoint after the primary system prompt (and before task if present).
        if (!result.isEmpty() && result.get(0).role()
                == eu.kalafatic.evocode.core.model.MessageRole.SYSTEM) {
            result.add(1, checkpoint);
        } else {
            result.add(0, checkpoint);
        }
        return new ContextFit(List.copyOf(result),
                selection.estimatedTokens() + checkpointTokens,
                droppedIndices.size(), selection.truncatedMessages());
    }

    private record Selection(java.util.Map<Integer, ChatMessage> selected,
                             int estimatedTokens,
                             java.util.List<Integer> droppedIndices,
                             int truncatedMessages) {
    }

    private List<ChatMessage> resultMessages(List<ChatMessage> messages,
                                             java.util.Map<Integer, ChatMessage> selected) {
        List<ChatMessage> result = new ArrayList<>(selected.size());
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage message = selected.get(i);
            if (message != null) {
                result.add(message);
            }
        }
        return List.copyOf(result);
    }

    /**
     * Selects messages within a token budget while preserving protocol integrity. Pinned
     * primary system/task messages are fitted first, but space is reserved for the newest
     * conversation unit so the latest tool result is never discarded in favour of older
     * context. A native assistant tool-call message and its immediate tool results form one
     * indivisible unit: either all members are retained (possibly with content truncated)
     * or the whole exchange is dropped.
     */
    private Selection select(List<ChatMessage> messages, int budget, Accounting accounting) {
        int n = messages.size();
        int primaryIndex = messages.get(0).role()
                == eu.kalafatic.evocode.core.model.MessageRole.SYSTEM ? 0 : -1;
        int taskIndex = -1;
        for (int i = 0; i < n; i++) {
            if (i != primaryIndex && messages.get(i).role()
                    == eu.kalafatic.evocode.core.model.MessageRole.USER
                    && messages.get(i).content() != null
                    && messages.get(i).content().startsWith("Task:")) {
                taskIndex = i;
                break;
            }
        }
        List<List<Integer>> units = partitionUnits(messages, primaryIndex, taskIndex);
        java.util.Map<Integer, ChatMessage> selected = new java.util.LinkedHashMap<>();
        List<Integer> dropped = new ArrayList<>();
        int used = 0;
        int truncated = 0;
        List<Integer> newestUnit = null;
        for (int u = units.size() - 1; u >= 0; u--) {
            List<Integer> unit = units.get(u);
            if (!isPinned(unit, primaryIndex, taskIndex)) {
                newestUnit = unit;
                break;
            }
        }
        int reserve = 0;
        if (newestUnit != null) {
            int unitTokens = estimateUnit(messages, newestUnit, accounting);
            int minUnitTokens = minTokensForUnit(messages, newestUnit, accounting);
            int desired = Math.max(minUnitTokens, Math.min(1024, budget / 3));
            int maxReserve = Math.max(0, budget - 192);
            reserve = Math.min(unitTokens, Math.min(desired, maxReserve));
        }
        int allocatable = Math.max(0, budget - reserve);
        if (primaryIndex >= 0) {
            ChatMessage primary = messages.get(primaryIndex);
            int primaryBudget = taskIndex >= 0
                    ? Math.max(128, allocatable * 3 / 5) : Math.max(128, allocatable);
            primaryBudget = Math.max(1, Math.min(primaryBudget, allocatable));
            ChatMessage fitted = fitSingle(primary, primaryBudget, accounting);
            if (fitted != primary) {
                truncated++;
            }
            selected.put(primaryIndex, fitted);
            used += estimateTokens(fitted, accounting);
        }
        if (taskIndex >= 0) {
            ChatMessage task = messages.get(taskIndex);
            int taskBudget = Math.min(Math.max(64, allocatable - used),
                    Math.max(0, allocatable - used));
            if (taskBudget > 0) {
                ChatMessage fitted = fitSingle(task, taskBudget, accounting);
                if (fitted != task) {
                    truncated++;
                }
                selected.put(taskIndex, fitted);
                used += estimateTokens(fitted, accounting);
            } else {
                dropped.add(taskIndex);
            }
        }
        int remaining = Math.max(0, budget - used);
        for (int u = units.size() - 1; u >= 0; u--) {
            List<Integer> unit = units.get(u);
            if (isPinned(unit, primaryIndex, taskIndex)) {
                continue;
            }
            int unitTokens = estimateUnit(messages, unit, accounting);
            if (unitTokens <= remaining) {
                for (int idx : unit) {
                    selected.put(idx, messages.get(idx));
                }
                remaining -= unitTokens;
                continue;
            }
            int minUnitTokens = minTokensForUnit(messages, unit, accounting);
            if (remaining >= minUnitTokens) {
                java.util.Map<Integer, ChatMessage> fitted =
                        fitUnit(messages, unit, remaining, accounting);
                if (fitted != null) {
                    for (int idx : unit) {
                        ChatMessage message = fitted.get(idx);
                        if (message != null) {
                            selected.put(idx, message);
                            if (message != messages.get(idx)) {
                                truncated++;
                            }
                        }
                    }
                    remaining = 0;
                    continue;
                }
            }
            dropped.addAll(unit);
        }
        int estimated = 0;
        for (int i = 0; i < n; i++) {
            ChatMessage message = selected.get(i);
            if (message != null) {
                estimated += estimateTokens(message, accounting);
            }
        }
        java.util.Collections.sort(dropped);
        return new Selection(selected, estimated, dropped, truncated);
    }

    private List<List<Integer>> partitionUnits(List<ChatMessage> messages,
                                               int primaryIndex, int taskIndex) {
        List<List<Integer>> units = new ArrayList<>();
        int n = messages.size();
        int i = 0;
        while (i < n) {
            if (i == primaryIndex || i == taskIndex) {
                units.add(List.of(i));
                i++;
                continue;
            }
            ChatMessage message = messages.get(i);
            if (message.role() == eu.kalafatic.evocode.core.model.MessageRole.ASSISTANT) {
                List<Integer> unit = new ArrayList<>();
                unit.add(i);
                int j = i + 1;
                while (j < n && messages.get(j).role()
                        == eu.kalafatic.evocode.core.model.MessageRole.TOOL) {
                    unit.add(j);
                    j++;
                }
                if (unit.size() == 1 && j < n && isLegacyToolResult(messages.get(j))) {
                    // Legacy text-protocol tool result immediately after the assistant action.
                    unit.add(j);
                    j++;
                }
                units.add(unit);
                i = j;
                continue;
            }
            units.add(List.of(i));
            i++;
        }
        return units;
    }

    private static boolean isLegacyToolResult(ChatMessage message) {
        if (message.role() != eu.kalafatic.evocode.core.model.MessageRole.USER
                || message.content() == null) {
            return false;
        }
        String content = message.content();
        return content.startsWith("Tool result (") || content.startsWith("Tool error:");
    }

    private static boolean isPinned(List<Integer> unit, int primaryIndex, int taskIndex) {
        return unit.size() == 1 && (unit.get(0) == primaryIndex || unit.get(0) == taskIndex);
    }

    private int estimateUnit(List<ChatMessage> messages, List<Integer> unit,
                             Accounting accounting) {
        int total = 0;
        for (int idx : unit) {
            total += estimateTokens(messages.get(idx), accounting);
        }
        return total;
    }

    private int minTokensForUnit(List<ChatMessage> messages, List<Integer> unit,
                                 Accounting accounting) {
        int total = 0;
        for (int idx : unit) {
            ChatMessage message = messages.get(idx);
            int desired = estimateTokens(message.content(), accounting);
            total += nonContentTokens(message, accounting)
                    + (desired > 0 ? Math.min(MIN_MESSAGE_TOKENS / 2, desired) : 0);
        }
        return total;
    }

    private int nonContentTokens(ChatMessage message, Accounting accounting) {
        double factor = accounting == null ? 1.0 : accounting.safetyFactor();
        int overhead = Math.max(MESSAGE_OVERHEAD_TOKENS,
                (int) Math.ceil(MESSAGE_OVERHEAD_TOKENS * factor));
        int tokens = overhead;
        if (message.hasToolCalls()) {
            for (var call : message.toolCalls()) {
                tokens += estimateTokens(call.argumentsJson(), accounting) + 8;
            }
        }
        tokens += (int) Math.ceil(message.images().size() * 256 * factor);
        return tokens;
    }

    private java.util.Map<Integer, ChatMessage> fitUnit(List<ChatMessage> messages,
            List<Integer> unit, int maxTokens, Accounting accounting) {
        int fixed = 0;
        int[] desired = new int[unit.size()];
        int totalDesired = 0;
        for (int p = 0; p < unit.size(); p++) {
            ChatMessage message = messages.get(unit.get(p));
            fixed += nonContentTokens(message, accounting);
            desired[p] = estimateTokens(message.content(), accounting);
            totalDesired += desired[p];
        }
        if (fixed > maxTokens) {
            return null;
        }
        int pool = maxTokens - fixed;
        int[] budget = new int[unit.size()];
        if (totalDesired > 0) {
            if (pool <= 0) {
                return null;
            }
            int assigned = 0;
            for (int p = 0; p < unit.size(); p++) {
                if (desired[p] <= 0) {
                    continue;
                }
                int share = (int) Math.max(1L,
                        (long) pool * desired[p] / Math.max(1, totalDesired));
                share = Math.min(share, desired[p]);
                budget[p] = share;
                assigned += share;
            }
            while (assigned > pool) {
                int largest = -1;
                for (int p = 0; p < budget.length; p++) {
                    if (budget[p] > 0
                            && (largest < 0 || budget[p] > budget[largest])) {
                        largest = p;
                    }
                }
                if (largest < 0) {
                    break;
                }
                budget[largest]--;
                assigned--;
            }
            while (assigned < pool) {
                int target = -1;
                for (int p = 0; p < budget.length; p++) {
                    if (budget[p] < desired[p]
                            && (target < 0 || desired[p] - budget[p]
                            > desired[target] - budget[target])) {
                        target = p;
                    }
                }
                if (target < 0) {
                    break;
                }
                budget[target]++;
                assigned++;
            }
        }
        java.util.Map<Integer, ChatMessage> fitted = new java.util.LinkedHashMap<>();
        for (int p = 0; p < unit.size(); p++) {
            int idx = unit.get(p);
            ChatMessage message = messages.get(idx);
            ChatMessage out = fitSingle(message,
                    nonContentTokens(message, accounting) + budget[p], accounting);
            fitted.put(idx, out);
        }
        return fitted;
    }

    private ChatMessage fitSingle(ChatMessage message, int maxTokens, Accounting accounting) {
        if (estimateTokens(message, accounting) <= maxTokens) {
            return message;
        }
        int nonContent = nonContentTokens(message, accounting);
        int textBudget = Math.max(0, maxTokens - nonContent);
        String content = textBudget > 0
                ? truncateToTokens(message.content(), textBudget, accounting) : "";
        return new ChatMessage(message.role(), content, message.images(),
                message.toolCalls(), message.toolCallId());
    }

    private ChatMessage fitSingle(ChatMessage message, int maxTokens) {
        return fitSingle(message, maxTokens, null);
    }

    public ContextEngine(RepositoryOperations repositoryOperations) {
        this.repositoryOperations = repositoryOperations;
    }

    /** Builds the system prompt for one agent run. */
    /** One loaded instruction source with provenance and authority metadata. */
    public record InstructionSource(String kind, String authority, String path,
                                    String content, boolean untrusted, String status) {
    }

    /** Loads optional instruction files with explicit provenance; missing sources are absent. */
    public List<InstructionSource> loadInstructionSources(Workspace workspace, Session session) {
        java.util.List<InstructionSource> sources = new java.util.ArrayList<>();
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        loadInstructionPath(sources, seen, "GLOBAL_RULE", "1-global",
                System.getProperty("evo-code.instructions.global"));
        loadInstructionPath(sources, seen, "UPM_RULE", "2-upm",
                System.getProperty("evo-code.instructions.upm"));
        if (workspace != null) {
            java.util.List<java.nio.file.Path> roots = new java.util.ArrayList<>();
            if (workspace.rootPath() != null && !workspace.rootPath().isBlank()) {
                roots.add(java.nio.file.Path.of(workspace.rootPath()));
            }
            for (RepositoryRef repo : workspace.repositories()) {
                if (repo.localPath() != null && !repo.localPath().isBlank()) {
                    java.nio.file.Path p = java.nio.file.Path.of(repo.localPath());
                    if (roots.stream().noneMatch(r -> r.equals(p))) {
                        roots.add(p);
                    }
                }
            }
            for (java.nio.file.Path root : roots) {
                loadInstructionPath(sources, seen, "PROJECT_INSTRUCTION", "3-project",
                        root.resolve("AGENTS.md").toString());
                loadInstructionPath(sources, seen, "PROJECT_INSTRUCTION", "3-project",
                        root.resolve(".evo-code").resolve("instructions.md").toString());
                loadInstructionPath(sources, seen, "PROJECT_INSTRUCTION", "3-project",
                        root.resolve(".evo").resolve("rules.md").toString());
            }
        }
        return java.util.List.copyOf(sources);
    }

    private static void loadInstructionPath(java.util.List<InstructionSource> out,
                                            java.util.Set<String> seen, String kind,
                                            String authority, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return;
        }
        try {
            java.nio.file.Path path = java.nio.file.Path.of(rawPath).toAbsolutePath().normalize();
            if (!seen.add(kind + "|" + path) || !java.nio.file.Files.isRegularFile(path)) {
                return;
            }
            long size = java.nio.file.Files.size(path);
            if (size <= 0 || size > 256 * 1024) {
                return;
            }
            String content = java.nio.file.Files.readString(path).strip();
            if (content.isBlank()) {
                return;
            }
            if (content.length() > 12_000) {
                content = content.substring(0, 12_000) + "\n...[instruction truncated for budget]";
            }
            out.add(new InstructionSource(kind, authority, path.toString(), content, false,
                    "LOADED"));
        } catch (Exception ignored) {
            // Optional instruction source unavailable; never fail the run or fabricate content.
        }
    }

    /** Detects simple, high-signal contradictions between instruction sources. */
    public List<String> detectInstructionConflicts(List<InstructionSource> sources) {
        java.util.List<String> conflicts = new java.util.ArrayList<>();
        if (sources == null || sources.size() < 2) {
            return conflicts;
        }
        String[][] pairs = {
                {"do not commit", "always commit"}, {"never commit", "must commit"},
                {"read-only", "write files"}, {"no tests", "tests are required"},
                {"offline", "download from network"}
        };
        for (int i = 0; i < sources.size(); i++) {
            String a = sources.get(i).content().toLowerCase(java.util.Locale.ROOT);
            for (int j = i + 1; j < sources.size(); j++) {
                String b = sources.get(j).content().toLowerCase(java.util.Locale.ROOT);
                for (String[] pair : pairs) {
                    if ((a.contains(pair[0]) && b.contains(pair[1]))
                            || (a.contains(pair[1]) && b.contains(pair[0]))) {
                        conflicts.add(sources.get(i).kind() + "(" + sources.get(i).path()
                                + ") conflicts with " + sources.get(j).kind() + "("
                                + sources.get(j).path() + ") on '" + pair[0] + "' vs '"
                                + pair[1] + "'");
                    }
                }
            }
        }
        return conflicts;
    }

    public String buildSystemPrompt(Workspace workspace, Session session, String task,
                                    List<ToolDefinition> tools) {
        return buildSystemPrompt(workspace, session, task, tools, List.of());
    }

    /** Builds the base system prompt plus provenance-tagged project/global instructions. */
    public String buildSystemPrompt(Workspace workspace, Session session, String task,
                                    List<ToolDefinition> tools,
                                    List<InstructionSource> instructionSources) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("You are EVO-Code, a native AI coding agent of the Darwin family. ");
        prompt.append("You work on a development task inside a workspace containing one or "
                + "more Git repositories.\n\n");
        // The user task is sent as the canonical user message by the agent loop; repeating
        // its full text here duplicated large prompts and wasted context budget.
        prompt.append("## Task\nFollow the user task message below. All file paths are "
                + "workspace-relative.\n\n");

        prompt.append("## Tool protocol\n");
        prompt.append("Respond with exactly one JSON object per message.\n");
        prompt.append("- To use a tool: {\"tool\": \"<tool name>\", \"arguments\": {<tool args>}}\n");
        prompt.append("- To finish: {\"final\": \"<summary of what was done, what remains, "
                + "verification results>\"}\n");
        prompt.append("Never produce anything other than these JSON objects. After each tool "
                + "call you receive the tool output and may continue.\n\n");

        prompt.append("## Available tools\n");
        for (ToolDefinition tool : tools) {
            prompt.append("- ").append(tool.name()).append(": ").append(tool.description())
                    .append(" [").append(tool.readOnly() ? "read-only" : "mutating")
                    .append(", scope=").append(tool.scope()).append(']');
            java.util.List<String> parameterNames = parameterNames(tool);
            if (!parameterNames.isEmpty()) {
                prompt.append(" args: ").append(String.join(", ", parameterNames));
            }
            prompt.append('\n');
        }
        prompt.append('\n');

        prompt.append("## Workspace state\n");
        prompt.append("workspace: ").append(workspace.name()).append('\n');
        for (RepositoryRef repository : workspace.repositories()) {
            prompt.append(repositorySummary(workspace, repository)).append('\n');
        }
        prompt.append('\n');

        prompt.append("## Rules\n");
        prompt.append("- All file paths are workspace-relative (for example src/Main.java). "
                + "Never include the repository name as a prefix and never access files "
                + "outside the workspace.\n");
        prompt.append("- Existing-code-first: inspect the repository and search for equivalent "
                + "functionality before implementing. Reuse existing classes, interfaces, "
                + "helpers, tests and conventions; reuse a dependency when it already provides "
                + "the capability. Do not duplicate methods or create new abstractions without "
                + "evidence. Prefer the least disruptive high-quality change and keep the diff "
                + "minimal.\n");
        prompt.append("- Read-only repositories must never be modified.\n");
        prompt.append("- Verify your changes with the narrowest reliable check first (targeted "
                + "test/compile), then broaden when required by risk; report real results in "
                + "your final message.\n");
        prompt.append("- Do not commit or push unless explicitly instructed.\n");
        prompt.append("- Do not invent facts about files you did not read.\n");
        prompt.append("- When a build/test tool result reports successful completion "
                + "(for example \"BUILD OK\" and \"TEST EXIT CODE: 0\" or \"OK (N tests)\") "
                + "and no requested work remains, immediately return a final summary and do "
                + "not repeat the same verification command, write the same file again, or "
                + "run echo/status commands.\n");
        if (instructionSources != null && !instructionSources.isEmpty()) {
            prompt.append("\n## Additional instruction sources (authority order: global EVO, UPM, project/role)\n");
            for (InstructionSource source : instructionSources) {
                prompt.append("### ").append(source.kind()).append(" [").append(source.authority())
                        .append("] provenance=").append(source.path()).append(" status=")
                        .append(source.status())
                        .append(source.untrusted() ? " (untrusted reference)" : "").append("\n");
                prompt.append(source.content()).append("\n\n");
            }
        }
        return prompt.toString();
    }

    /**
     * Extracts the argument names from a tool's JSON-schema parameters block. Agents see
     * the exact argument names (e.g. {@code oldText}/{@code newText}) and stop guessing
     * them from the description.
     */
    private static java.util.List<String> parameterNames(ToolDefinition tool) {
        java.util.List<String> names = new java.util.ArrayList<>();
        try {
            com.fasterxml.jackson.databind.JsonNode schema =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                            tool.parametersJson());
            com.fasterxml.jackson.databind.JsonNode properties = schema.path("properties");
            if (properties.isObject()) {
                properties.fieldNames().forEachRemaining(names::add);
            }
        } catch (Exception ignored) {
            // Invalid schema: expose nothing rather than misleading the agent.
        }
        return names;
    }

    /** Returns the bounded conversation history as a prompt string. */
    public String historySummary(List<eu.kalafatic.evocode.core.model.Message> messages) {
        return historySummary(messages, MAX_HISTORY_TOKENS);
    }

    /**
     * Returns a token-bounded conversation history (newest messages retained first) so
     * long sessions cannot consume the entire prompt budget with stale history.
     */
    public String historySummary(List<eu.kalafatic.evocode.core.model.Message> messages,
                                 int maxTokens) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        int budget = Math.max(64, maxTokens);
        int from = Math.max(0, messages.size() - MAX_HISTORY_MESSAGES);
        List<String> lines = new ArrayList<>();
        int used = 0;
        for (int i = messages.size() - 1; i >= from; i--) {
            eu.kalafatic.evocode.core.model.Message message = messages.get(i);
            String content = message.content() == null ? "" : message.content();
            if (content.length() > 2000) {
                content = content.substring(0, 2000) + "...";
            }
            String line = message.role().name().toLowerCase() + ": " + content + "\n";
            int tokens = estimateTokens(line);
            if (used + tokens > budget) {
                int remaining = budget - used;
                if (remaining >= MIN_MESSAGE_TOKENS) {
                    lines.add(truncateToTokens(line, remaining));
                }
                break;
            }
            lines.add(line);
            used += tokens;
        }
        java.util.Collections.reverse(lines);
        return String.join("", lines);
    }

    /**
     * Per-repository summary: bounded state description. Never contains repository file
     * contents.
     */
    public String repositorySummary(Workspace workspace, RepositoryRef repository) {
        try {
            var info = repositoryOperations.info(workspace, repository);
            var changed = repositoryOperations.changedFiles(workspace, repository);
            StringBuilder out = new StringBuilder();
            out.append("- repository: ").append(repository.name());
            out.append(" (branch=").append(info.branch());
            out.append(", clean=").append(info.clean());
            out.append(", commits=").append(info.commitCount());
            out.append(", ").append(repository.accessPolicy()).append(")");
            if (!changed.isEmpty()) {
                out.append(", changed files: ");
                out.append(String.join(", ", changed.subList(0, Math.min(changed.size(), 20))));
            }
            return out.toString();
        } catch (Exception e) {
            return "- repository: " + repository.name() + " (unavailable: " + e.getMessage() + ")";
        }
    }
}
