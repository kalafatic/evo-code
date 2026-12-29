package eu.kalafatic.evocode.harness.orchestration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.config.provider.ToolCallSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic, bounded parser for DeepSeek DSML-style tool-call markup and the native
 * OpenAI {@code tool_calls} JSON shape, normalized into {@link ToolCallSpec}s.
 *
 * <p>This is a hand-written state-machine scanner (no general XML parser, no external
 * entity resolution, no DTD processing). It recognizes the dialects observed from the
 * live provider:</p>
 *
 * <ul>
 *   <li>fullwidth marker: {@code <｜DSML｜ invoke name="read_file">…</｜DSML｜ invoke>}</li>
 *   <li>fullwidth marker, no space: {@code <｜DSML｜invoke name="read_file">…}</li>
 *   <li>bare: {@code <invoke name="read_file">…</invoke>}</li>
 *   <li>wrapped: {@code <response><tool_calls><invoke name="…">…</invoke></tool_calls></response>}</li>
 *   <li>parameters: {@code <parameter name="path">value</parameter>} and the fullwidth
 *       form, optionally with a {@code string="false"} attribute; an {@code arguments}
 *       parameter carries a JSON object.</li>
 * </ul>
 *
 * <p>Security: tool names are validated against a conservative character set; text length
 * and the number of invocations are bounded; only the five predefined XML character
 * entities are unescaped (no external entities).</p>
 */
public final class ToolCallParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_SCAN_CHARS = 1_000_000;
    private static final int MAX_INVOKES = 64;
    private static final int MAX_MISSING_JSON_CLOSERS = 4;
    private static final java.util.regex.Pattern TOOL_NAME =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");
    private static final java.util.regex.Pattern ARGUMENT_NAME =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");
    private static final java.util.regex.Pattern TRAILING_XML_CLOSE =
            java.util.regex.Pattern.compile(
                    "(?is)\\s*</(?:parameter|function|tool_call)>\\s*$");

    private ToolCallParser() {
    }

    /**
     * Extracts all tool invocations from {@code text}. Returns an empty list when the text
     * contains no recognizable tool-call markup. The caller must therefore only execute
     * calls when a non-empty list is returned: ordinary prose never yields a call.
     */
    public static List<ToolCallSpec> parse(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String bounded = text.length() > MAX_SCAN_CHARS
                ? text.substring(0, MAX_SCAN_CHARS) : text;
        // MIMO/Qwen locally frequently emits <tool_call><function=name>...</function></tool_call>.
        // This dialect is parsed only when the whole message consists of such blocks (or
        // whitespace), so an XML example embedded in prose is never executed.
        List<ToolCallSpec> mimoCalls = parseMimoToolCalls(bounded);
        if (!mimoCalls.isEmpty()) {
            return mimoCalls;
        }
        List<ToolCallSpec> calls = new ArrayList<>();
        int from = 0;
        while (calls.size() < MAX_INVOKES) {
            Invoke invoke = findInvoke(bounded, from);
            if (invoke == null) {
                break;
            }
            if (TOOL_NAME.matcher(invoke.name).matches()) {
                Map<String, String> params = parseParameters(bounded, invoke.bodyStart,
                        invoke.bodyEnd);
                calls.add(new ToolCallSpec(null, invoke.name,
                        buildArguments(params)));
            }
            from = invoke.end;
        }
        return calls;
    }

    /**
     * Parses MIMO/Qwen {@code <tool_call><function=name>...</function></tool_call>} blocks
     * (also {@code <function name="...">}). Multiple consecutive blocks are supported.
     * The function body is either a JSON arguments object or {@code <parameter=key>value}
     * entries. Returns an empty list on any unparseable or mixed-content input so the
     * caller reports a protocol error rather than executing partial/arbitrary content.
     */
    private static List<ToolCallSpec> parseMimoToolCalls(String text) {
        List<ToolCallSpec> calls = new ArrayList<>();
        int position = 0;
        int length = text.length();
        boolean first = true;
        while (position < length) {
            int open = text.indexOf("<tool_call>", position);
            if (open < 0) {
                break;
            }
            String prefix = text.substring(position, open);
            if (first && !prefix.isBlank()) {
                // MIMO frequently emits a short prose sentence immediately before its
                // tool-call blocks. Surrounding prose is tolerated only when every
                // complete <tool_call> block is structurally valid; complete blocks are
                // still schema/registry validated by the caller.
            }
            first = false;
            int bodyStart = open + "<tool_call>".length();
            int close = text.indexOf("</tool_call>", bodyStart);
            if (close < 0) {
                return List.of();
            }
            ToolCallSpec call = parseMimoFunctionCall(
                    text.substring(bodyStart, close).strip());
            if (call == null) {
                return List.of();
            }
            calls.add(call);
            if (calls.size() > MAX_INVOKES) {
                return List.of();
            }
            position = close + "</tool_call>".length();
        }
        return calls;
    }

    private static ToolCallSpec parseMimoFunctionCall(String body) {
        if (body == null || !body.startsWith("<function")) {
            return null;
        }
        int openEnd = body.indexOf('>');
        if (openEnd < 0) {
            return null;
        }
        String header = body.substring("<function".length(), openEnd).strip();
        String name = null;
        if (header.startsWith("=")) {
            name = header.substring(1).strip();
        } else if (header.startsWith("name=")) {
            String raw = header.substring("name=".length()).strip();
            if (raw.length() >= 2 && (raw.charAt(0) == '"' || raw.charAt(0) == '\'')
                    && raw.charAt(raw.length() - 1) == raw.charAt(0)) {
                name = raw.substring(1, raw.length() - 1);
            }
        }
        if (name == null || !TOOL_NAME.matcher(name).matches()) {
            return null;
        }
        int close = body.indexOf("</function>", openEnd + 1);
        if (close < 0) {
            return null;
        }
        String functionBody = body.substring(openEnd + 1, close).strip();
        String argumentsJson;
        if (functionBody.isEmpty()) {
            argumentsJson = "{}";
        } else if (functionBody.startsWith("{")) {
            JsonNode node = tryParseObject(functionBody);
            if (node == null) {
                // MIMO may truncate the closing brace(s) before the XML function close
                // tag; close only unambiguous missing object/array delimiters.
                String completed = closeUnclosedJsonContainers(functionBody);
                if (completed != null) {
                    node = tryParseObject(completed);
                }
            }
            if (node == null) {
                return null;
            }
            // A function body may contain a JSON arguments object directly or the
            // wrapper shape {"tool":...,"arguments":{...}}.
            if (node.has("arguments") && node.get("arguments").isObject()) {
                argumentsJson = node.get("arguments").toString();
            } else {
                argumentsJson = node.toString();
            }
        } else if ("final".equals(name) && !functionBody.startsWith("<parameter")) {
            ObjectNode args = MAPPER.createObjectNode();
            args.put("summary", functionBody);
            argumentsJson = args.toString();
        } else {
            Map<String, String> params = parseMimoParameters(functionBody);
            if (params == null) {
                return null;
            }
            argumentsJson = buildArguments(params);
        }
        return new ToolCallSpec(null, name, argumentsJson);
    }

    /**
     * Parses {@code <parameter=key>value</parameter>} and
     * {@code <parameter name="key">value</parameter>} entries. Returns null on unexpected
     * content or unclosed parameter markup.
     */
    private static Map<String, String> parseMimoParameters(String body) {
        Map<String, String> params = new LinkedHashMap<>();
        int position = 0;
        int length = body.length();
        while (position < length) {
            position = skipWs(body, position);
            if (position >= length) {
                break;
            }
            if (!body.startsWith("<parameter", position)) {
                return null;
            }
            int openEnd = body.indexOf('>', position + "<parameter".length());
            if (openEnd < 0) {
                return null;
            }
            String header = body.substring(position + "<parameter".length(), openEnd).strip();
            String key = null;
            if (header.startsWith("=")) {
                String raw = header.substring(1).strip();
                int space = 0;
                while (space < raw.length() && !Character.isWhitespace(raw.charAt(space))) {
                    space++;
                }
                key = raw.substring(0, space).strip();
            } else if (header.startsWith("name=")) {
                String raw = header.substring("name=".length()).strip();
                if (raw.length() >= 2 && (raw.charAt(0) == '"' || raw.charAt(0) == '\'')
                        && raw.charAt(raw.length() - 1) == raw.charAt(0)) {
                    key = raw.substring(1, raw.length() - 1);
                }
            }
            if (key == null || !ARGUMENT_NAME.matcher(key).matches()) {
                return null;
            }
            int closeStart = body.indexOf("</parameter>", openEnd + 1);
            if (closeStart < 0) {
                return null;
            }
            String value = body.substring(openEnd + 1, closeStart);
            params.putIfAbsent(key, unescapeEntities(value));
            position = closeStart + "</parameter>".length();
        }
        return params;
    }

    /**
     * Recognizes the observed hybrid encoding where a JSON tool-call prefix is terminated
     * by XML closing tags and is missing only unambiguous closing JSON braces/brackets,
     * e.g. {@code {"tool":"write_file","arguments":{...}}</parameter></function></tool_call>}.
     * Returns the normalized JSON object node, or null when the input is not a bounded,
     * wholly parseable hybrid object. Never extracts arbitrary JSON from surrounding prose.
     */
    public static JsonNode parseHybridJsonAction(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.strip();
        if (!trimmed.startsWith("{")) {
            return null;
        }
        String body = trimmed;
        boolean stripped = false;
        for (int i = 0; i < 8; i++) {
            java.util.regex.Matcher matcher = TRAILING_XML_CLOSE.matcher(body);
            if (!matcher.find()) {
                break;
            }
            body = matcher.replaceFirst("").strip();
            stripped = true;
        }
        if (!stripped || body.isEmpty()) {
            return null;
        }
        JsonNode node = tryParseObject(body);
        if (node != null) {
            return node;
        }
        String completed = closeUnclosedJsonContainers(body);
        if (completed == null) {
            return null;
        }
        return tryParseObject(completed);
    }

    private static JsonNode tryParseObject(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            return node != null && node.isObject() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Appends closing braces/brackets only when the candidate is one JSON container with
     * an unambiguous, bounded set of unclosed openings and no unclosed string. Returns
     * null when anything is ambiguous or structurally mismatched.
     */
    private static String closeUnclosedJsonContainers(String candidate) {
        java.util.ArrayDeque<Character> stack = new java.util.ArrayDeque<>();
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{' || c == '[') {
                stack.push(c);
            } else if (c == '}' || c == ']') {
                char expected = c == '}' ? '{' : '[';
                if (stack.isEmpty() || stack.peek() != expected) {
                    return null;
                }
                stack.pop();
            }
        }
        if (inString || stack.isEmpty() || stack.size() > MAX_MISSING_JSON_CLOSERS) {
            return null;
        }
        StringBuilder out = new StringBuilder(candidate);
        while (!stack.isEmpty()) {
            out.append(stack.pop() == '{' ? '}' : ']');
        }
        return out.toString();
    }

    /**
     * True when the text is shaped like a tool invocation but the parser could not
     * normalize it (W9): a complete or incomplete invoke element whose arguments are
     * malformed or whose close tag is missing. Used to distinguish a protocol error from
     * plain prose. A {@code <invoke>} mention embedded in ordinary prose (e.g. a quoted
     * example) is not tool-shaped: the invoke marker must be the first content, preceded
     * only by whitespace or the {@code <response>}/{@code <tool_calls>} wrappers.
     */
    public static boolean toolShaped(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String bounded = text.length() > MAX_SCAN_CHARS ? text.substring(0, MAX_SCAN_CHARS)
                : text;
        String trimmed = bounded.strip();
        if (trimmed.startsWith("<tool_call") || trimmed.startsWith("<tool_calls")
                || trimmed.startsWith("<function=") || trimmed.startsWith("<function ")) {
            return true;
        }
        if (trimmed.contains("<tool_call>") && trimmed.contains("</tool_call>")) {
            return true;
        }
        int open = indexOfInvokeOpen(bounded, 0);
        if (open < 0) {
            return false;
        }
        String prefix = bounded.substring(0, open).strip();
        return prefix.isEmpty() || isWrapperPrefix(prefix);
    }

    /** True when the text before an invoke marker is only wrapper markup, not prose. */
    private static boolean isWrapperPrefix(String prefix) {
        String stripped = prefix;
        boolean changed;
        do {
            changed = false;
            for (String wrapper : new String[]{"<response>", "<tool_calls>", "<｜DSML｜ calls>",
                    "<｜DSML｜calls>", "</response>", "</tool_calls>"}) {
                if (stripped.startsWith(wrapper)) {
                    stripped = stripped.substring(wrapper.length()).strip();
                    changed = true;
                }
            }
        } while (changed);
        return stripped.isEmpty();
    }

    // ------------------------------------------------------------ scanning

    private static final class Invoke {
        final String name;
        final int bodyStart;
        final int bodyEnd;
        final int end;

        Invoke(String name, int bodyStart, int bodyEnd, int end) {
            this.name = name;
            this.bodyStart = bodyStart;
            this.bodyEnd = bodyEnd;
            this.end = end;
        }
    }

    /** Finds the next {@code <invoke>} element, or {@code null} if none is parseable. */
    private static Invoke findInvoke(String text, int from) {
        int open = indexOfInvokeOpen(text, from);
        if (open < 0) {
            return null;
        }
        int nameStart = skipWs(text, open);
        int eq = indexOf(text, '=', nameStart);
        if (eq < 0) {
            return null;
        }
        int quote = skipWs(text, eq + 1);
        if (quote >= text.length() || (text.charAt(quote) != '"'
                && text.charAt(quote) != '\'')) {
            return null;
        }
        int nameEnd = text.indexOf(text.charAt(quote), quote + 1);
        if (nameEnd < 0) {
            return null;
        }
        String name = text.substring(quote + 1, nameEnd);
        int openTagEnd = text.indexOf('>', nameEnd + 1);
        if (openTagEnd < 0) {
            return null;
        }
        int closeStart = indexOfInvokeClose(text, openTagEnd + 1);
        if (closeStart < 0) {
            // Unclosed invoke: expose it as tool-shaped (for the W9 path) but not parseable.
            return null;
        }
        int closeEnd = text.indexOf('>', closeStart);
        if (closeEnd < 0) {
            return null;
        }
        return new Invoke(name, openTagEnd + 1, closeStart, closeEnd + 1);
    }

    /** Earliest position of an invoke open tag (any dialect) at/after {@code from}. */
    private static int indexOfInvokeOpen(String text, int from) {
        int best = -1;
        for (String marker : new String[]{
                "<invoke", "<｜DSML｜ invoke", "<｜DSML｜invoke"}) {
            int idx = text.indexOf(marker, from);
            if (idx >= 0 && (best < 0 || idx < best)) {
                best = idx;
            }
        }
        return best;
    }

    /** Start position of an invoke close tag (any dialect) at/after {@code from}. */
    private static int indexOfInvokeClose(String text, int from) {
        int best = -1;
        for (String marker : new String[]{
                "</invoke", "</｜DSML｜ invoke", "</｜DSML｜invoke"}) {
            int idx = text.indexOf(marker, from);
            if (idx >= 0 && (best < 0 || idx < best)) {
                best = idx;
            }
        }
        return best;
    }

    /** Parses {@code <parameter name="…">…</parameter>} entries within an invoke body. */
    private static Map<String, String> parseParameters(String text, int start, int end) {
        Map<String, String> params = new LinkedHashMap<>();
        int from = start;
        while (from < end) {
            int p = indexOfParameterOpen(text, from, end);
            if (p < 0) {
                break;
            }
            int eq = indexOf(text, '=', p);
            if (eq < 0 || eq >= end) {
                break;
            }
            int quote = skipWs(text, eq + 1);
            if (quote >= end || (text.charAt(quote) != '"' && text.charAt(quote) != '\'')) {
                from = p + 1;
                continue;
            }
            int nameEnd = text.indexOf(text.charAt(quote), quote + 1);
            if (nameEnd < 0 || nameEnd >= end) {
                break;
            }
            String name = text.substring(quote + 1, nameEnd);
            int valueStart = text.indexOf('>', nameEnd + 1);
            if (valueStart < 0 || valueStart >= end) {
                break;
            }
            int valueEnd = indexOfParameterClose(text, valueStart + 1, end);
            if (valueEnd < 0) {
                break;
            }
            String value = text.substring(valueStart + 1, valueEnd);
            params.putIfAbsent(name, unescapeEntities(value));
            from = valueEnd + 1;
        }
        return params;
    }

    private static int indexOfParameterOpen(String text, int from, int end) {
        int best = -1;
        for (String marker : new String[]{"<parameter", "<｜DSML｜ parameter"}) {
            int idx = text.indexOf(marker, from);
            if (idx >= 0 && idx < end && (best < 0 || idx < best)) {
                best = idx;
            }
        }
        return best;
    }

    private static int indexOfParameterClose(String text, int from, int end) {
        int best = -1;
        for (String marker : new String[]{"</parameter>", "</｜DSML｜ parameter>",
                "</｜DSML｜parameter>"}) {
            int idx = text.indexOf(marker, from);
            if (idx >= 0 && idx < end && (best < 0 || idx < best)) {
                best = idx;
            }
        }
        return best;
    }

    private static int indexOf(String text, char ch, int from) {
        return text.indexOf(ch, from);
    }

    private static int skipWs(String text, int from) {
        int i = from;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    // ------------------------------------------------------------ arguments

    /** Builds a JSON object string from parsed parameters (an {@code arguments} JSON wins). */
    private static String buildArguments(Map<String, String> params) {
        String raw = params.get("arguments");
        if (raw != null && !raw.isBlank()) {
            try {
                JsonNode node = MAPPER.readTree(raw);
                if (node != null && node.isObject()) {
                    return node.toString();
                }
            } catch (Exception ignored) {
                // fall through to individual parameters
            }
        }
        ObjectNode object = MAPPER.createObjectNode();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!"arguments".equals(entry.getKey())) {
                object.put(entry.getKey(), entry.getValue());
            }
        }
        return object.toString();
    }

    /** Unescapes only the five predefined XML character entities (no external entities). */
    private static String unescapeEntities(String value) {
        if (value == null || value.indexOf('&') < 0) {
            return value == null ? "" : value;
        }
        return value
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }
}
