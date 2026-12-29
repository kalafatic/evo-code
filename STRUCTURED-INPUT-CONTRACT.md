# Structured User Input — Authoritative Contract

This document defines the single structured-input contract shared by EVO-Code (the
engineering harness) and EVO-Studio (the independent IDE/client). It is the wire and
persistence shape for one logical user turn carrying a main prompt plus quoted selections,
anchored comments and file attachments.

The EVO-Code implementation is authoritative:
- Core model: `eu.kalafatic.evocode.core.model.StructuredInput` and its component records
  (`ContentAttachment`, `ContextQuote`, `ContextComment`).
- JSON codec: `eu.kalafatic.evocode.harness.context.StructuredInputJson`.
- Canonical rendering: `eu.kalafatic.evocode.core.model.StructuredInputAssembler`.

EVO-Studio mirrors the same semantics in `eu.kalafatic.dstudio.core.inference`
(`InferenceStructuredInput`, `InferenceAttachment`, `InferenceQuote`, `InferenceComment`,
`StructuredInputRenderer`) and forwards quote/comment structure to EVO-Code through the
`EvoCodeHarnessAdapter` when EVO-Code is the selected harness.

## JSON shape (version 1)

```json
{
  "version": 1,
  "text": "main prompt (may be empty when context is present)",
  "attachments": [
    { "id": "...", "sessionId": "...", "filename": "...", "mimeType": "...",
      "sizeBytes": 0, "checksum": "sha256:...", "status": "TEXT_EXTRACTED",
      "error": "" }
  ],
  "quotes": [
    { "id": "q1", "text": "exact selected text", "sourceType": "assistant",
      "sourceMessageId": "m1", "startOffset": 0, "endOffset": 20,
      "contextBefore": "...", "contextAfter": "...", "order": 0 }
  ],
  "comments": [
    { "id": "c1", "text": "user comment", "quoteId": "q1",
      "sourceMessageId": "m1", "selectedText": "exact selected text", "order": 0 }
  ]
}
```

Field semantics are identical on both sides. Extra fields are ignored; missing fields
default to empty/zero. Ordering is preserved by list order (the `order` field is a hint).

## Attachment states

`status` is one of:
- `UPLOADED` — stored, not yet processed.
- `AVAILABLE` — stored and resolvable.
- `TEXT_EXTRACTED` — text content was extracted (inlined into the prompt).
- `BINARY_AVAILABLE` — stored, no analyzable text (image/PDF; may be delivered as
  multimodal input where the provider supports it).
- `PROCESSING` — transient.
- `UNSUPPORTED` — stored but the format was not analyzed.
- `FAILED` — storage/processing failed; `error` holds the reason.

## Source references

Quote/comment `sourceMessageId` references the durable message identity. The direct-chat
SSE `done` frame echoes the persisted assistant `messageId`; clients remap temporary
streaming ids to that durable id before submission. Offsets and surrounding context are
preserved when available.

## Backward compatibility

A submission with no `quotes`/`comments`/`attachments` is a plain-text turn (`task` or
`text` only) and is stored without structured metadata.
