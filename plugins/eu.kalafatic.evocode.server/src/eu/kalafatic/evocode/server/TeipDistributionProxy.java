package eu.kalafatic.evocode.server;

import fi.iki.elonen.NanoHTTPD;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Thin same-origin forwarding endpoint for the shared TEIP Distribution service.
 * No Torrent or Git implementation lives in EVO-Code; the request is delegated
 * to the authoritative Evolution TEIP service (default http://127.0.0.1:28080)
 * preserving method, query, JSON body, bearer authorization and response.
 */
final class TeipDistributionProxy {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    private TeipDistributionProxy() {}

    static boolean matches(String path) {
        return path != null && (path.startsWith("/teip/v1/torrent")
                || path.startsWith("/teip/v1/git")
                || path.startsWith("/teip/v1/distribution"));
    }

    static String baseUrl() {
        String configured = System.getProperty("evo.teip.evolution.url");
        if (configured == null || configured.isBlank()) configured = System.getenv("EVO_TEIP_URL");
        if (configured == null || configured.isBlank()) configured = "http://127.0.0.1:28080";
        return configured.endsWith("/") ? configured.substring(0, configured.length() - 1) : configured;
    }

    static NanoHTTPD.Response forward(NanoHTTPD.IHTTPSession session) {
        try {
            String path = session.getUri();
            String query = session.getQueryParameterString();
            String target = baseUrl() + path + (query == null || query.isBlank() ? "" : "?" + query);
            String method = session.getMethod().name();
            String body = "";
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                Map<String, String> files = new HashMap<>();
                session.parseBody(files);
                body = files.getOrDefault("postData", "");
            }
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target))
                    .timeout(Duration.ofSeconds(60));
            String auth = session.getHeaders().get("authorization");
            if (auth != null && !auth.isBlank()) builder.header("Authorization", auth);
            String contentType = session.getHeaders().get("content-type");
            if (contentType == null || contentType.isBlank()) contentType = "application/json";
            builder.header("Content-Type", contentType);
            builder.method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            HttpResponse<byte[]> response = HTTP.send(builder.build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            String responseText = new String(response.body(), StandardCharsets.UTF_8);
            NanoHTTPD.Response.Status status = NanoHTTPD.Response.Status.lookup(response.statusCode());
            if (status == null) status = NanoHTTPD.Response.Status.INTERNAL_ERROR;
            String responseMime = response.headers().firstValue("Content-Type")
                    .orElse("application/json");
            NanoHTTPD.Response out = NanoHTTPD.newFixedLengthResponse(status,
                    responseMime, responseText);
            out.addHeader("Cache-Control", "no-cache");
            return out;
        } catch (Exception e) {
            String msg = "{\"error\":{\"code\":\"UPSTREAM_UNAVAILABLE\",\"message\":\""
                    + jsonEscape(upstreamReason(e)) + "\",\"retryable\":true}}";
            NanoHTTPD.Response.IStatus badGateway = new NanoHTTPD.Response.IStatus() {
                @Override public String getDescription() { return "502 Bad Gateway"; }
                @Override public int getRequestStatus() { return 502; }
            };
            return NanoHTTPD.newFixedLengthResponse(badGateway,
                    "application/json; charset=utf-8", msg);
        }
    }

    private static String upstreamReason(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) m = e.getClass().getSimpleName();
        return "Evolution TEIP service unavailable at " + baseUrl() + ": " + m;
    }

    private static String jsonEscape(String v) {
        if (v == null) return "";
        return v.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }
}
