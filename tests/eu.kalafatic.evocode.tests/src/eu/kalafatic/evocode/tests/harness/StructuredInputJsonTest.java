package eu.kalafatic.evocode.tests.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.core.model.StructuredInput;
import eu.kalafatic.evocode.harness.context.StructuredInputJson;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wire/persistence codec of the structured user turn. */
class StructuredInputJsonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parsesMultipleQuotesCommentsAndAttachmentReferences() {
        String json = """
                {
                  "text": "Review this",
                  "quotes": [
                    {"id":"q1","text":"Quoted A","sourceType":"assistant",
                     "sourceMessageId":"m1","startOffset":3,"endOffset":11,
                     "contextBefore":"x","contextAfter":"y","order":0}
                  ],
                  "comments": [
                    {"id":"c1","text":"Fix this","quoteId":"q1",
                     "sourceMessageId":"m1","selectedText":"Quoted A","order":0},
                    {"id":"c2","text":"And this","sourceMessageId":"m2",
                     "selectedText":"Quoted B","order":1}
                  ],
                  "attachments": [{"id":"a1","filename":"A.java",
                    "mimeType":"text/x-java","sizeBytes":10,"checksum":"sha256:x",
                    "status":"AVAILABLE"}]
                }
                """;
        StructuredInput parsed = StructuredInputJson.parse(json);

        assertEquals("Review this", parsed.text());
        assertEquals(1, parsed.quotes().size());
        assertEquals("Quoted A", parsed.quotes().get(0).text());
        assertEquals(3, parsed.quotes().get(0).startOffset());
        assertEquals(2, parsed.comments().size());
        assertEquals("q1", parsed.comments().get(0).quoteId());
        assertEquals("Quoted B", parsed.comments().get(1).selectedText());
        assertEquals(1, parsed.attachments().size());
        assertEquals("A.java", parsed.attachments().get(0).filename());
    }

    @Test
    void roundTripPreservesAssociationsAndOrdering() {
        StructuredInput input = new StructuredInput("prompt",
                java.util.List.of(new ContentAttachment("a1", "s1", "A.java",
                        "text/x-java", 10, "sha256:x", "path",
                        ContentAttachment.AVAILABLE, "class A {}", "", java.time.Instant.now())),
                java.util.List.of(new eu.kalafatic.evocode.core.model.ContextQuote("q1",
                        "quote", "assistant", "m1", 1, 6, "b", "a", 0)),
                java.util.List.of(new eu.kalafatic.evocode.core.model.ContextComment("c1",
                        "comment", "q1", "m1", "quote", 0)));

        String json = StructuredInputJson.writeString(input);
        StructuredInput restored = StructuredInputJson.parseMetadata(json);

        assertEquals(input.text(), restored.text());
        assertEquals(1, restored.quotes().size());
        assertEquals("q1", restored.quotes().get(0).id());
        assertEquals(1, restored.comments().size());
        assertEquals("c1", restored.comments().get(0).id());
        // Attachment metadata is preserved as a reference; extracted text is resolved by
        // the attachment service and never duplicated into the message metadata.
        assertEquals(1, restored.attachments().size());
        assertEquals(null, restored.attachments().get(0).textContent());
        assertTrue(json.contains("\"version\":1"));
    }

    @Test
    void rejectsEmptyCommentsAndQuotes() {
        assertThrows(IllegalArgumentException.class, () -> StructuredInputJson.parse(
                "{\"comments\":[{\"text\":\"  \"}]}"));
        assertThrows(IllegalArgumentException.class, () -> StructuredInputJson.parse(
                "{\"quotes\":[{\"text\":\"\"}]}"));
    }

    @Test
    void plainTaskBodyRemainsBackwardCompatible() {
        StructuredInput parsed = StructuredInputJson.parse(
                "{\"task\":\"plain task\"}");
        assertEquals("plain task", parsed.text());
        assertTrue(parsed.quotes().isEmpty());
        assertTrue(parsed.comments().isEmpty());
        assertTrue(parsed.attachments().isEmpty());
    }
}
