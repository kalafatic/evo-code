package eu.kalafatic.evocode.harness.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.core.model.ContextComment;
import eu.kalafatic.evocode.core.model.ContextQuote;
import eu.kalafatic.evocode.core.model.StructuredInput;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Wire/persistence codec for the canonical structured user turn.
 *
 * <p>The public contract deliberately uses JSON strings, never Jackson node types:
 * every OSGi bundle in the family embeds its own Jackson copy, and exposing
 * {@code JsonNode} in a cross-bundle signature causes loader-constraint violations.
 * Callers parse their own request body and hand the JSON text to this codec.</p>
 */
public final class StructuredInputJson {

    public static final int MAX_ELEMENTS = 100;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private StructuredInputJson() {
    }

    /** Parses a request body (or persisted metadata) into the canonical structure. */
    public static StructuredInput parse(String json) {
        if (json == null || json.isBlank()) {
            return StructuredInput.empty();
        }
        try {
            return parseNode(MAPPER.readTree(json));
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid structured input JSON: "
                    + e.getMessage());
        }
    }

    /** Parses persisted message metadata; malformed metadata degrades to empty. */
    public static StructuredInput parseMetadata(String metadataJson) {
        if (metadataJson == null || metadataJson.isBlank()
                || metadataJson.equals("{}")) {
            return StructuredInput.empty();
        }
        try {
            return parseNode(MAPPER.readTree(metadataJson));
        } catch (Exception e) {
            return StructuredInput.empty();
        }
    }

    /** Serializes the structure to a compact JSON string (attachment reference form). */
    public static String writeString(StructuredInput input) {
        return writeNode(input).toString();
    }

    private static StructuredInput parseNode(JsonNode body) {
        if (body == null || body.isMissingNode() || body.isNull()) {
            return StructuredInput.empty();
        }
        String text = firstText(body, "text", "task", "prompt");
        List<ContentAttachment> attachments = parseAttachments(body.path("attachments"));
        List<ContextQuote> quotes = parseQuotes(body.path("quotes"));
        List<ContextComment> comments = parseComments(body.path("comments"));
        return new StructuredInput(text, attachments, quotes, comments);
    }

    /** Serializes the structure (attachment reference form, no extracted payload). */
    private static ObjectNode writeNode(StructuredInput input) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("version", 1);
        root.put("text", input.text());

        ArrayNode attachments = root.putArray("attachments");
        for (ContentAttachment attachment : input.attachments()) {
            ObjectNode node = attachments.addObject();
            node.put("id", attachment.id());
            node.put("sessionId", attachment.sessionId());
            node.put("filename", attachment.filename());
            node.put("mimeType", attachment.mimeType());
            node.put("sizeBytes", attachment.sizeBytes());
            node.put("checksum", attachment.checksum());
            node.put("status", attachment.status());
            node.put("error", attachment.error());
            node.put("createdAt", attachment.createdAt().toString());
        }

        ArrayNode quotes = root.putArray("quotes");
        for (ContextQuote quote : input.quotes()) {
            ObjectNode node = quotes.addObject();
            node.put("id", quote.id());
            node.put("text", quote.text());
            node.put("sourceType", quote.sourceType());
            node.put("sourceMessageId", quote.sourceMessageId());
            node.put("startOffset", quote.startOffset());
            node.put("endOffset", quote.endOffset());
            node.put("contextBefore", quote.contextBefore());
            node.put("contextAfter", quote.contextAfter());
            node.put("order", quote.order());
        }

        ArrayNode comments = root.putArray("comments");
        for (ContextComment comment : input.comments()) {
            ObjectNode node = comments.addObject();
            node.put("id", comment.id());
            node.put("text", comment.text());
            node.put("quoteId", comment.quoteId());
            node.put("sourceMessageId", comment.sourceMessageId());
            node.put("selectedText", comment.selectedText());
            node.put("order", comment.order());
        }
        return root;
    }

    private static List<ContentAttachment> parseAttachments(JsonNode node) {
        List<ContentAttachment> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        if (node.size() > MAX_ELEMENTS) {
            throw new IllegalArgumentException("Too many attachments (max "
                    + MAX_ELEMENTS + ")");
        }
        int index = 0;
        for (JsonNode entry : node) {
            if (entry.isTextual()) {
                result.add(new ContentAttachment(entry.asText(), null, entry.asText(),
                        "application/octet-stream", 0, "", "", ContentAttachment.AVAILABLE,
                        null, "", Instant.now()));
                continue;
            }
            String id = entry.path("id").asText("");
            if (id.isBlank()) {
                throw new IllegalArgumentException("Attachment entry #" + index
                        + " has no id; upload the file before submitting it");
            }
            result.add(new ContentAttachment(id,
                    entry.path("sessionId").asText(null),
                    entry.path("filename").asText(id),
                    entry.path("mimeType").asText("application/octet-stream"),
                    entry.path("sizeBytes").asLong(0),
                    entry.path("checksum").asText(""),
                    entry.path("storageRef").asText(""),
                    entry.path("status").asText(ContentAttachment.AVAILABLE),
                    null,
                    entry.path("error").asText(""),
                    parseInstant(entry.path("createdAt").asText(null))));
            index++;
        }
        return result;
    }

    private static List<ContextQuote> parseQuotes(JsonNode node) {
        List<ContextQuote> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        if (node.size() > MAX_ELEMENTS) {
            throw new IllegalArgumentException("Too many quotes (max "
                    + MAX_ELEMENTS + ")");
        }
        int index = 0;
        for (JsonNode entry : node) {
            String text = firstText(entry, "text", "selectedText", "selection");
            if (text.isBlank()) {
                throw new IllegalArgumentException("Quote #" + index
                        + " is empty; select text before quoting it");
            }
            String id = firstText(entry, "id");
            if (id.isBlank()) {
                id = "quote-" + UUID.randomUUID();
            }
            result.add(new ContextQuote(id, text,
                    firstText(entry, "sourceType"),
                    firstText(entry, "sourceMessageId", "messageId"),
                    entry.path("startOffset").asInt(-1),
                    entry.path("endOffset").asInt(-1),
                    firstText(entry, "contextBefore"),
                    firstText(entry, "contextAfter"),
                    entry.path("order").asLong(index)));
            index++;
        }
        return result;
    }

    private static List<ContextComment> parseComments(JsonNode node) {
        List<ContextComment> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        if (node.size() > MAX_ELEMENTS) {
            throw new IllegalArgumentException("Too many comments (max "
                    + MAX_ELEMENTS + ")");
        }
        int index = 0;
        for (JsonNode entry : node) {
            String text = firstText(entry, "text", "comment");
            if (text.isBlank()) {
                throw new IllegalArgumentException("Comment #" + index
                        + " is empty; enter a comment or remove it");
            }
            String id = firstText(entry, "id");
            if (id.isBlank()) {
                id = "comment-" + UUID.randomUUID();
            }
            result.add(new ContextComment(id, text,
                    firstText(entry, "quoteId"),
                    firstText(entry, "sourceMessageId", "messageId"),
                    firstText(entry, "selectedText"),
                    entry.path("order").asLong(index)));
            index++;
        }
        return result;
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.path(field);
            if (value.isTextual()) {
                return value.asText("");
            }
        }
        return "";
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return Instant.now();
        }
        try {
            return Instant.parse(value);
        } catch (RuntimeException e) {
            return Instant.now();
        }
    }
}
