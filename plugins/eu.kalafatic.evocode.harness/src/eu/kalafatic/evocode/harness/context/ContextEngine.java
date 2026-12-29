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
        if (messages == null || messages.isEmpty()) {
            return new ContextFit(List.of(), 0, 0, 0);
        }
        int budget = Math.max(256, maxPromptTokens);
        int total = messages.stream().mapToInt(ContextEngine::estimateTokens).sum();
        if (total <= budget) {
            return new ContextFit(List.copyOf(messages), total, 0, 0);
        }
        java.util.Map<Integer, ChatMessage> selected = new java.util.LinkedHashMap<>();
        int used = 0;
        int truncated = 0;
        int dropped = 0;
        int primaryIndex = messages.get(0).role()
                == eu.kalafatic.evocode.core.model.MessageRole.SYSTEM ? 0 : -1;
        int taskIndex = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (i != primaryIndex && messages.get(i).role()
                    == eu.kalafatic.evocode.core.model.MessageRole.USER
                    && messages.get(i).content().startsWith("Task:")) {
                taskIndex = i;
                break;
            }
        }
        if (primaryIndex >= 0) {
            ChatMessage primary = messages.get(primaryIndex);
            int primaryBudget = taskIndex >= 0 ? Math.max(128, budget * 3 / 5) : budget;
            ChatMessage fitted = fitSingle(primary, primaryBudget);
            if (fitted != primary) {
                truncated++;
            }
            selected.put(primaryIndex, fitted);
            used += estimateTokens(fitted);
        }
        if (taskIndex >= 0) {
            ChatMessage task = messages.get(taskIndex);
            int taskBudget = Math.max(64, budget - used);
            ChatMessage fitted = fitSingle(task, taskBudget);
            if (fitted != task) {
                truncated++;
            }
            selected.put(taskIndex, fitted);
            used += estimateTokens(fitted);
        }
        int remaining = Math.max(0, budget - used);
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (selected.containsKey(i)) {
                continue;
            }
            ChatMessage message = messages.get(i);
            int tokens = estimateTokens(message);
            if (tokens <= remaining) {
                selected.put(i, message);
                remaining -= tokens;
                continue;
            }
            if (remaining >= MIN_MESSAGE_TOKENS) {
                ChatMessage fitted = fitSingle(message, remaining);
                if (fitted != message) {
                    truncated++;
                }
                selected.put(i, fitted);
                remaining = 0;
            } else {
                dropped++;
            }
        }
        List<ChatMessage> result = new ArrayList<>(selected.size());
        int estimated = 0;
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage message = selected.get(i);
            if (message != null) {
                result.add(message);
                estimated += estimateTokens(message);
            }
        }
        return new ContextFit(List.copyOf(result), estimated, dropped, truncated);
    }

    /** Calibrated fit-to-budget variant used by the agent loop. */
    public ContextFit fitToBudget(List<ChatMessage> messages, int maxPromptTokens,
                                  Accounting accounting) {
        if (accounting == null || Math.abs(accounting.safetyFactor() - 1.0) < 0.0001) {
            return fitToBudget(messages, maxPromptTokens);
        }
        if (messages == null || messages.isEmpty()) {
            return new ContextFit(List.of(), 0, 0, 0);
        }
        int budget = Math.max(256, maxPromptTokens);
        int total = messages.stream().mapToInt(m -> estimateTokens(m, accounting)).sum();
        if (total <= budget) {
            return new ContextFit(List.copyOf(messages), total, 0, 0);
        }
        java.util.Map<Integer, ChatMessage> selected = new java.util.LinkedHashMap<>();
        int used = 0;
        int truncated = 0;
        int dropped = 0;
        int primaryIndex = messages.get(0).role()
                == eu.kalafatic.evocode.core.model.MessageRole.SYSTEM ? 0 : -1;
        int taskIndex = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (i != primaryIndex && messages.get(i).role()
                    == eu.kalafatic.evocode.core.model.MessageRole.USER
                    && messages.get(i).content().startsWith("Task:")) {
                taskIndex = i;
                break;
            }
        }
        if (primaryIndex >= 0) {
            ChatMessage primary = messages.get(primaryIndex);
            int primaryBudget = taskIndex >= 0 ? Math.max(128, budget * 3 / 5) : budget;
            ChatMessage fitted = fitSingle(primary, primaryBudget, accounting);
            if (fitted != primary) {
                truncated++;
            }
            selected.put(primaryIndex, fitted);
            used += estimateTokens(fitted, accounting);
        }
        if (taskIndex >= 0) {
            ChatMessage task = messages.get(taskIndex);
            int taskBudget = Math.max(64, budget - used);
            ChatMessage fitted = fitSingle(task, taskBudget, accounting);
            if (fitted != task) {
                truncated++;
            }
            selected.put(taskIndex, fitted);
            used += estimateTokens(fitted, accounting);
        }
        int remaining = Math.max(0, budget - used);
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (selected.containsKey(i)) {
                continue;
            }
            ChatMessage message = messages.get(i);
            int tokens = estimateTokens(message, accounting);
            if (tokens <= remaining) {
                selected.put(i, message);
                remaining -= tokens;
                continue;
            }
            if (remaining >= MIN_MESSAGE_TOKENS) {
                ChatMessage fitted = fitSingle(message, remaining, accounting);
                if (fitted != message) {
                    truncated++;
                }
                selected.put(i, fitted);
                remaining = 0;
            } else {
                dropped++;
            }
        }
        List<ChatMessage> result = new ArrayList<>(selected.size());
        int estimated = 0;
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage message = selected.get(i);
            if (message != null) {
                result.add(message);
                estimated += estimateTokens(message, accounting);
            }
        }
        return new ContextFit(List.copyOf(result), estimated, dropped, truncated);
    }

    /**
     * Context-preserving compaction used by the agent loop. Unlike raw truncation it keeps
     * primary instructions + user task + newest messages, and folds older dropped messages
     * into a bounded structured checkpoint (explicit marker, file paths/commands/evidence
     * snippets retained) instead of silently deleting all prior context.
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
        ContextFit fit = accounting == null || Math.abs(accounting.safetyFactor() - 1.0) < 0.0001
                ? fitToBudget(messages, selectionBudget)
                : fitToBudget(messages, selectionBudget, accounting);
        if (fit.droppedMessages() == 0) {
            return fit;
        }
        java.util.Set<String> keptKeys = new java.util.HashSet<>();
        for (ChatMessage kept : fit.messages()) {
            keptKeys.add(kept.role() + "\u0000" + kept.content());
        }
        List<ChatMessage> dropped = new ArrayList<>();
        for (ChatMessage original : messages) {
            String key = original.role() + "\u0000" + original.content();
            if (!keptKeys.contains(key)) {
                dropped.add(original);
            }
        }
        if (dropped.isEmpty()) {
            return fit;
        }
        int budget = Math.max(256, maxPromptTokens);
        int remaining = Math.max(0, budget - fit.estimatedTokens());
        int checkpointBudget = Math.min(remaining, Math.max(48, Math.min(512, budget / 6)));
        if (checkpointBudget < 32) {
            return fit;
        }
        StringBuilder summary = new StringBuilder("[Context checkpoint] ")
                .append(dropped.size()).append(" older message(s) compacted to preserve task state; ")
                .append("explicit evidence snippets follow:\n");
        int limit = Math.min(dropped.size(), 12);
        // Prefer the most recent dropped messages, preserving important paths/commands.
        for (int i = dropped.size() - limit; i < dropped.size(); i++) {
            ChatMessage d = dropped.get(i);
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
            return fit;
        }
        List<ChatMessage> result = new ArrayList<>(fit.messages());
        // Place the checkpoint after the primary system prompt (and before task if present).
        if (!result.isEmpty() && result.get(0).role()
                == eu.kalafatic.evocode.core.model.MessageRole.SYSTEM) {
            result.add(1, checkpoint);
        } else {
            result.add(0, checkpoint);
        }
        return new ContextFit(List.copyOf(result), fit.estimatedTokens() + checkpointTokens,
                fit.droppedMessages(), fit.truncatedMessages());
    }

    private ChatMessage fitSingle(ChatMessage message, int maxTokens, Accounting accounting) {
        if (estimateTokens(message, accounting) <= maxTokens) {
            return message;
        }
        double factor = accounting == null ? 1.0 : accounting.safetyFactor();
        int textBudget = Math.max(16, maxTokens - MESSAGE_OVERHEAD_TOKENS
                - (int) Math.ceil(message.images().size() * 256 * factor)
                - (message.hasToolCalls() ? 16 : 0));
        String content = truncateToTokens(message.content(), textBudget, accounting);
        return new ChatMessage(message.role(), content, message.images(),
                message.toolCalls(), message.toolCallId());
    }

    private ChatMessage fitSingle(ChatMessage message, int maxTokens) {
        if (estimateTokens(message) <= maxTokens) {
            return message;
        }
        int textBudget = Math.max(16, maxTokens - MESSAGE_OVERHEAD_TOKENS
                - message.images().size() * 256 - (message.hasToolCalls() ? 16 : 0));
        String content = truncateToTokens(message.content(), textBudget);
        return new ChatMessage(message.role(), content, message.images(),
                message.toolCalls(), message.toolCallId());
    }

    public ContextEngine(RepositoryOperations repositoryOperations) {
        this.repositoryOperations = repositoryOperations;
    }

    /** Builds the system prompt for one agent run. */
    public String buildSystemPrompt(Workspace workspace, Session session, String task,
                                    List<ToolDefinition> tools) {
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
