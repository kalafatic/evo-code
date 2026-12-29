package eu.kalafatic.evocode.harness.remote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Discovers and registers EVO-Studio's Eclipse-native tools through its HTTP tool
 * surface. Eclipse-specific operations stay in EVO-Studio (live Workbench/JDT context);
 * EVO-Code exposes them to the agent as ordinary tools without duplicating their logic.
 *
 * <p>The integration is optional: when no endpoint is configured or EVO-Studio is not
 * running, no tools are registered and the rest of the harness is unchanged. Discovery is
 * retried so start-order does not matter.</p>
 */
public final class RemoteEclipseToolProvider {

    public static final String SYS_ENDPOINT = "evo-code.eclipse.endpoint";
    public static final String ENV_ENDPOINT = "EVO_CODE_ECLIPSE_ENDPOINT";
    public static final String SYS_TOKEN = "evo-code.eclipse.token";

    private final String endpoint;
    private final String token;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    private RemoteEclipseToolProvider(String endpoint, String token) {
        this.endpoint = endpoint.endsWith("/")
                ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.token = token == null ? "" : token;
    }

    /** Starts discovery when an endpoint is configured; otherwise does nothing. */
    public static void startIfConfigured(ToolRegistry registry) {
        String endpoint = System.getProperty(SYS_ENDPOINT);
        if (endpoint == null || endpoint.isBlank()) {
            endpoint = System.getenv(ENV_ENDPOINT);
        }
        if (endpoint == null || endpoint.isBlank() || registry == null) {
            return;
        }
        String token = System.getProperty(SYS_TOKEN, "");
        RemoteEclipseToolProvider provider = new RemoteEclipseToolProvider(endpoint, token);
        provider.start(registry);
    }

    private void start(ToolRegistry registry) {
        Thread discovery = new Thread(() -> discover(registry),
                "evo-code-eclipse-tool-discovery");
        discovery.setDaemon(true);
        discovery.start();
    }

    private void discover(ToolRegistry registry) {
        for (int attempt = 0; attempt < 20; attempt++) {
            try {
                JsonNode catalog = get("/api/eclipse/v1/tools");
                JsonNode tools = catalog.path("tools");
                if (tools.isArray() && !tools.isEmpty()) {
                    int registered = 0;
                    for (JsonNode tool : tools) {
                        String name = tool.path("name").asText("");
                        if (name.isBlank()) {
                            continue;
                        }
                        try {
                            registry.register(new RemoteEclipseTool(name, tool));
                            registered++;
                        } catch (IllegalArgumentException alreadyRegistered) {
                            // idempotent discovery: another attempt won the race
                        }
                    }
                    if (registered > 0) {
                        return;
                    }
                }
            } catch (Exception e) {
                // EVO-Studio not ready yet: retry
            }
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private JsonNode get(String path) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint + path))
                .timeout(Duration.ofSeconds(10)).GET();
        if (!token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        HttpResponse<String> response = http.send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + response.statusCode());
        }
        return mapper.readTree(response.body());
    }

    private final class RemoteEclipseTool implements Tool {
        private final String name;
        private final ToolDefinition definition;

        RemoteEclipseTool(String name, JsonNode catalogEntry) {
            this.name = name;
            String description = catalogEntry.path("description").asText("");
            String schema = "{\"type\":\"object\",\"properties\":{}}";
            JsonNode inputSchema = catalogEntry.path("inputSchema");
            if (inputSchema.isObject()) {
                schema = inputSchema.toString();
            }
            boolean readOnly = catalogEntry.path("readOnly").asBoolean(true);
            boolean workbench = catalogEntry.path("requiresWorkbench").asBoolean(false);
            ToolScope scope;
            try {
                scope = ToolScope.valueOf(catalogEntry.path("scope")
                        .asText("REPOSITORY"));
            } catch (IllegalArgumentException e) {
                scope = ToolScope.REPOSITORY;
            }
            this.definition = new ToolDefinition(name,
                    description + (workbench
                            ? " [requires the Eclipse Workbench; EVO-Studio provides live "
                                    + "editor/selection context]"
                            : " [live Eclipse workspace model provided by EVO-Studio]"),
                    schema, readOnly, scope);
        }

        @Override
        public ToolDefinition definition() {
            return definition;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            try {
                Map<String, Object> body = arguments == null ? Map.of() : arguments;
                HttpRequest.Builder builder = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint + "/api/eclipse/v1/tools/" + name))
                        .timeout(Duration.ofSeconds(60))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                mapper.writeValueAsString(body)));
                if (!token.isBlank()) {
                    builder.header("Authorization", "Bearer " + token);
                }
                HttpResponse<String> response = http.send(builder.build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    return ToolResult.failure("Eclipse tool HTTP " + response.statusCode()
                            + ": " + response.body());
                }
                JsonNode result = mapper.readTree(response.body());
                if (!result.path("success").asBoolean(false)) {
                    return ToolResult.failure("Eclipse tool failed: "
                            + result.path("error").asText("unknown error"));
                }
                JsonNode output = result.path("output");
                return ToolResult.ok(output.isTextual() ? output.asText()
                        : output.toString());
            } catch (Exception e) {
                return ToolResult.failure("Eclipse tool unavailable: " + e.getMessage());
            }
        }
    }
}
