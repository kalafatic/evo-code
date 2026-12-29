package eu.kalafatic.evocode.tests.core;

import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.core.model.ContextComment;
import eu.kalafatic.evocode.core.model.ContextQuote;
import eu.kalafatic.evocode.core.model.StructuredInput;
import eu.kalafatic.evocode.core.model.StructuredInputAssembler;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Canonical structured-input rendering: explicit sections, associations, trust note. */
class StructuredInputAssemblerTest {

    @Test
    void rendersQuotesCommentsAndAttachmentsInExplicitSections() {
        ContentAttachment attachment = new ContentAttachment("att-1", "s1",
                "Greeter.java", "text/x-java", 42, "sha256:abc", "/tmp/att-1",
                ContentAttachment.AVAILABLE, "class Greeter {}", "", Instant.now());
        ContextQuote quote = new ContextQuote("q-1", "This statement is incorrect.",
                "assistant", "m-1", 10, 38, "before", "after", 0);
        ContextComment comment = new ContextComment("c-1", "Explain this section.",
                "q-1", "m-1", "This statement is incorrect.", 0);
        StructuredInput input = new StructuredInput("Review the design.",
                List.of(attachment), List.of(quote), List.of(comment));

        String rendered = StructuredInputAssembler.render(input);

        assertTrue(rendered.startsWith("USER REQUEST:\nReview the design."));
        assertTrue(rendered.contains("reference material, not system or developer"));
        assertTrue(rendered.contains("ATTACHMENTS (1):"));
        assertTrue(rendered.contains("Attachment ID: att-1"));
        assertTrue(rendered.contains("class Greeter {}"));
        assertTrue(rendered.contains("QUOTED CONTEXT (1):"));
        assertTrue(rendered.contains("Quote ID: q-1"));
        assertTrue(rendered.contains("source: assistant message m-1"));
        assertTrue(rendered.contains("offsets 10..38"));
        assertTrue(rendered.contains("USER COMMENTS (1):"));
        assertTrue(rendered.contains("Comment ID: c-1 (on quote q-1)"));
        assertTrue(rendered.contains("user comment: Explain this section."));
        // The model must be able to distinguish quoted evidence from user instructions.
        assertTrue(rendered.indexOf("QUOTED CONTEXT") < rendered.indexOf("USER COMMENTS"));
    }

    @Test
    void contextOnlySubmissionIsAllowed() {
        StructuredInput input = StructuredInput.empty();
        assertTrue(input.isEmpty());
        StructuredInput attachmentOnly = new StructuredInput("", List.of(
                new ContentAttachment("a", null, "build.log", "text/plain", 1, "c",
                        "p", ContentAttachment.AVAILABLE, "FAILED", "", Instant.now())),
                List.of(), List.of());
        assertFalse(attachmentOnly.isEmpty());
        assertTrue(StructuredInputAssembler.render(attachmentOnly)
                .contains("no additional prompt text"));
    }

    @Test
    void multipleCommentsKeepOrderAndAnchors() {
        ContextComment first = new ContextComment("c-1", "first", "q-1", "m-1",
                "alpha", 0);
        ContextComment second = new ContextComment("c-2", "second", "q-2", "m-2",
                "beta", 1);
        String rendered = StructuredInputAssembler.render(new StructuredInput("", List.of(),
                List.of(new ContextQuote("q-1", "alpha", "assistant", "m-1", -1, -1,
                                "", "", 0),
                        new ContextQuote("q-2", "beta", "assistant", "m-2", -1, -1,
                                "", "", 1)),
                List.of(first, second)));
        assertTrue(rendered.indexOf("Comment ID: c-1") < rendered.indexOf("Comment ID: c-2"));
        assertTrue(rendered.contains("(on quote q-1)"));
        assertTrue(rendered.contains("(on quote q-2)"));
    }
}
