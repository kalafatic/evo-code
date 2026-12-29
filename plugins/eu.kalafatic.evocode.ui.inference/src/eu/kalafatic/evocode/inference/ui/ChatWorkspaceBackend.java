package eu.kalafatic.evocode.inference.ui;

import eu.kalafatic.evocode.inference.ui.model.AnchoredComment;
import eu.kalafatic.evocode.inference.ui.model.QuoteSelection;

import java.util.List;

/**
 * Product-side implementation of the inference workspace. The presentation bundle is
 * backend-agnostic: EVO-Code implements this over its session/agent execution API,
 * DStudio implements it over its inference engines and harness adapters.
 *
 * <p>All methods are invoked on the SWT display thread; implementations must return
 * quickly and perform backend work asynchronously.</p>
 */
public interface ChatWorkspaceBackend {

    /** Called once after the composite is created. */
    void init(ChatWorkspaceUi ui);

    /** Reload selector options, status and sessions from the registries. */
    void refreshConfiguration();

    /** A selector changed; the option id is non-null when a selection exists. */
    void selectorChanged(String selectorId, String optionId);

    /** Sends the prompt (plus optional local file attachments) for execution. */
    void sendMessage(String text, List<String> attachmentPaths);

    /**
     * Sends one structured user turn: prompt text, quoted selections, anchored comments
     * and attachment paths in a single logical submission. Products that have not yet
     * adopted the structured contract keep the default implementation, which preserves
     * the legacy prompt path and renders the context explicitly (never silently
     * discarding it).
     */
    default void sendStructured(String text, List<QuoteSelection> quotes,
                                List<AnchoredComment> comments,
                                List<String> attachmentPaths) {
        sendStructured(text, quotes, comments, attachmentPaths, false);
    }

    /**
     * Sends one structured user turn, optionally as a coding task. The default keeps the
     * legacy behavior and renders the context explicitly.
     */
    default void sendStructured(String text, List<QuoteSelection> quotes,
                                List<AnchoredComment> comments,
                                List<String> attachmentPaths, boolean task) {
        String prompt = StructuredPrompt.render(text, quotes, comments);
        if (task) {
            runTask(prompt, attachmentPaths);
        } else {
            sendMessage(prompt, attachmentPaths);
        }
    }

    /** Stops the current generation/execution. Idempotent. */
    void stopGeneration();

    /**
     * Runs the prompt as a coding task through the selected execution backend
     * (harness). Products without a separate task path may leave the default
     * implementation, which routes the prompt to {@link #sendMessage}.
     */
    default void runTask(String text, List<String> attachmentPaths) {
        sendMessage(text, attachmentPaths);
    }

    /** Creates a new conversation session with the current selections. */
    void createSession();

    void openSession(String sessionId);

    void renameSession(String sessionId, String newTitle);

    void deleteSession(String sessionId);

    void refreshSessions();

    /** Executes a search with the given pattern in the active context. */
    void runSearch(String pattern);

    /** Called when the workspace is disposed. */
    void dispose();
}
