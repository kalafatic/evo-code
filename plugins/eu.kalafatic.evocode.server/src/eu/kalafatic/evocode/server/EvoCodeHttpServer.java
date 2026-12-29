package eu.kalafatic.evocode.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fi.iki.elonen.NanoHTTPD;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * EVO-Code HTTP API server (NanoHTTPD, family convention).
 *
 * <p>REST endpoints under {@code /api/v1}, SSE event streams under
 * {@code /api/v1/events/stream}. Handlers contain no business logic: every operation
 * goes through the application services. Error responses use a top-level envelope
 * consistent with the family TEIP error model.</p>
 */
public final class EvoCodeHttpServer extends NanoHTTPD {

    public static final String API_PREFIX = "/api/v1";

    private final EvoCodeApi api;
    private final StaticContent staticContent;

    public EvoCodeHttpServer(String host, int port, EvoCodeApi api) {
        this(host, port, api, null);
    }

    public EvoCodeHttpServer(String host, int port, EvoCodeApi api, StaticContent staticContent) {
        super(host, port);
        this.api = api;
        this.staticContent = staticContent;
    }

    @Override
    public Response serve(IHTTPSession session) {
        String path = session.getUri();
        String token = session.getHeaders().getOrDefault("authorization", "");
        if (path.startsWith(API_PREFIX) && !api.isAuthorized(token)) {
            return json(Response.Status.UNAUTHORIZED, api.error("AUTHENTICATION_FAILED",
                    "Missing or invalid bearer token", null, false));
        }
        try {
            if (TeipDistributionProxy.matches(path)) {
                return TeipDistributionProxy.forward(session);
            }
            if (path.equals("/health")) {
                EvoCodeApi.ApiPayload payload = api.dispatch(session.getMethod().name(), path, session);
                return json(statusOf(payload.status()), payload.body());
            }
            if (path.equals(API_PREFIX + "/events/stream")) {
                return serveEventStream(session);
            }
            if (path.equals(API_PREFIX + "/inference/chat/stream")
                    && session.getMethod().name().equals("POST")) {
                return serveInferenceStream(session);
            }
            if (path.startsWith(API_PREFIX)) {
                EvoCodeApi.ApiPayload payload = api.dispatch(session.getMethod().name(), path, session);
                return json(statusOf(payload.status()), payload.body());
            }
            return serveStatic(path);
        } catch (Exception e) {
            return json(Response.Status.INTERNAL_ERROR,
                    api.error("INTERNAL_ERROR", String.valueOf(e.getMessage()), null, false));
        }
    }

    private Response serveStatic(String path) {
        if (staticContent == null) {
            return json(Response.Status.NOT_FOUND,
                    api.error("NOT_FOUND", "No web content configured", null, false));
        }
        try {
            String relative = sanitize(path);
            java.io.InputStream stream = staticContent.open(relative);
            if (stream == null) {
                // Explicit files (settings.html, *.js, *.css, …) must 404 when absent.
                // Only extensionless application routes fall back to the SPA shell,
                // so a missing Settings page can never silently render the Web app.
                if (relative.contains(".")) {
                    return json(Response.Status.NOT_FOUND,
                            api.error("NOT_FOUND", "Resource not found: " + path,
                                    null, false));
                }
                stream = staticContent.open("index.html");
            }
            if (stream == null) {
                return json(Response.Status.NOT_FOUND,
                        api.error("NOT_FOUND", "Resource not found: " + path, null, false));
            }
            byte[] bytes = stream.readAllBytes();
            stream.close();
            Response response = newFixedLengthResponse(Response.Status.OK,
                    mimeTypeOf(relative), new java.io.ByteArrayInputStream(bytes),
                    bytes.length);
            response.addHeader("Cache-Control", "no-cache");
            return response;
        } catch (Exception e) {
            return json(Response.Status.INTERNAL_ERROR,
                    api.error("INTERNAL_ERROR", String.valueOf(e.getMessage()), null, false));
        }
    }

    private static String sanitize(String path) {
        String relative = path.startsWith("/") ? path.substring(1) : path;
        if (relative.isBlank()) {
            return "index.html";
        }
        while (relative.contains("..")) {
            relative = relative.replace("..", "");
        }
        while (relative.startsWith("/")) {
            relative = relative.substring(1);
        }
        return relative.isBlank() ? "index.html" : relative;
    }

    private static String mimeTypeOf(String path) {
        String lower = path.toLowerCase();
        if (lower.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (lower.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) {
            return "application/javascript; charset=utf-8";
        }
        if (lower.endsWith(".json")) {
            return "application/json; charset=utf-8";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".ico")) {
            return "image/x-icon";
        }
        if (lower.endsWith(".txt") || lower.endsWith(".md")) {
            return "text/plain; charset=utf-8";
        }
        if (lower.endsWith(".woff2")) {
            return "font/woff2";
        }
        return "application/octet-stream";
    }

    private Response serveEventStream(IHTTPSession session) {
        Map<String, String> params = session.getParms();
        String sessionId = params.get("sessionId");
        long lastEventId = parseLastEventId(session.getHeaders());
        InputStream stream = api.openEventStream(sessionId, lastEventId);
        if (stream == null) {
            return json(Response.Status.BAD_REQUEST,
                    api.error("VALIDATION_FAILED", "Missing sessionId parameter", null, false));
        }
        Response response = newChunkedResponse(Response.Status.OK, "text/event-stream", stream);
        response.addHeader("Cache-Control", "no-cache");
        response.addHeader("Connection", "keep-alive");
        return response;
    }

    /** Parses the standard SSE {@code Last-Event-ID} request header (case-insensitive). */
    private static long parseLastEventId(Map<String, String> headers) {
        if (headers == null) {
            return 0;
        }
        String value = headers.get("last-event-id");
        if (value == null || value.isBlank()) {
            value = headers.get("Last-Event-ID");
        }
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Direct inference chat streaming: SSE tokens over the runtime adapter stream. */
    private Response serveInferenceStream(IHTTPSession session) {
        try {
            String body = readBody(session);
            InputStream stream = api.openInferenceStream(body);
            Response response = newChunkedResponse(Response.Status.OK,
                    "text/event-stream; charset=utf-8", stream);
            response.addHeader("Cache-Control", "no-cache");
            response.addHeader("Connection", "keep-alive");
            return response;
        } catch (IllegalArgumentException e) {
            return json(Response.Status.BAD_REQUEST,
                    api.error("VALIDATION_FAILED", e.getMessage(), null, false));
        } catch (IllegalStateException e) {
            return json(Response.Status.SERVICE_UNAVAILABLE,
                    api.error("SERVICE_UNAVAILABLE", e.getMessage(), null, false));
        } catch (Exception e) {
            return json(Response.Status.INTERNAL_ERROR,
                    api.error("INTERNAL_ERROR", String.valueOf(e.getMessage()), null, false));
        }
    }

    static Response json(Response.Status status, String body) {
        Response response = newFixedLengthResponse(status, "application/json", body);
        // Same-origin web UI; no wildcard CORS. A reverse proxy may add an explicit
        // allow-list when a separate browser origin is genuinely required.
        response.addHeader("Vary", "Origin");
        return response;
    }

    private static Response.Status statusOf(int code) {
        return switch (code) {
            case 200 -> Response.Status.OK;
            case 400 -> Response.Status.BAD_REQUEST;
            case 401 -> Response.Status.UNAUTHORIZED;
            case 403 -> Response.Status.FORBIDDEN;
            case 404 -> Response.Status.NOT_FOUND;
            case 405 -> Response.Status.METHOD_NOT_ALLOWED;
            case 409 -> Response.Status.CONFLICT;
            case 422 -> Response.Status.BAD_REQUEST;
            case 500 -> Response.Status.INTERNAL_ERROR;
            case 503 -> Response.Status.SERVICE_UNAVAILABLE;
            case 504 -> Response.Status.REQUEST_TIMEOUT;
            default -> Response.Status.INTERNAL_ERROR;
        };
    }

    static String readBody(IHTTPSession session) throws IOException {
        Map<String, String> files = new java.util.HashMap<>();
        try {
            session.parseBody(files);
        } catch (Exception e) {
            throw new IOException("Failed to read request body", e);
        }
        String body = files.get("postData");
        if (body == null) {
            // NanoHTTPD stores PUT bodies in a temporary file under the "content" key.
            String contentPath = files.get("content");
            if (contentPath != null && !contentPath.isBlank()) {
                try {
                    body = Files.readString(Path.of(contentPath), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IOException("Failed to read request body", e);
                }
            }
        }
        return body != null ? body : "";
    }
}
