package eu.kalafatic.dcode.harness.context;

import eu.kalafatic.dcode.config.provider.ChatMessage;
import eu.kalafatic.dcode.core.model.RepositoryRef;
import eu.kalafatic.dcode.core.model.Session;
import eu.kalafatic.dcode.core.model.Workspace;
import eu.kalafatic.dcode.harness.tool.ToolDefinition;
import eu.kalafatic.dcode.repositories.service.RepositoryOperations;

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
                == eu.kalafatic.dcode.core.model.MessageRole.SYSTEM ? 0 : -1;
        int taskIndex = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (i != primaryIndex && messages.get(i).role()
                    == eu.kalafatic.dcode.core.model.MessageRole.USER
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
        prompt.append("## Task\n").append(task).append("\n\n");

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
        prompt.append("- All file paths are workspace-relative. Never access files outside "
                + "the workspace.\n");
        prompt.append("- Read-only repositories must never be modified.\n");
        prompt.append("- Verify your changes: run the build and tests where available, and "
                + "report real results in your final message.\n");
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
    public String historySummary(List<eu.kalafatic.dcode.core.model.Message> messages) {
        return historySummary(messages, MAX_HISTORY_TOKENS);
    }

    /**
     * Returns a token-bounded conversation history (newest messages retained first) so
     * long sessions cannot consume the entire prompt budget with stale history.
     */
    public String historySummary(List<eu.kalafatic.dcode.core.model.Message> messages,
                                 int maxTokens) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        int budget = Math.max(64, maxTokens);
        int from = Math.max(0, messages.size() - MAX_HISTORY_MESSAGES);
        List<String> lines = new ArrayList<>();
        int used = 0;
        for (int i = messages.size() - 1; i >= from; i--) {
            eu.kalafatic.dcode.core.model.Message message = messages.get(i);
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
