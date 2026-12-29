package eu.kalafatic.evocode.tests.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import eu.kalafatic.evocode.client.EvoCodeApiClient;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.system.EvoCodeConfigurationService;
import eu.kalafatic.evocode.core.config.CoreConfiguration;
import eu.kalafatic.evocode.core.config.InMemoryConfigurationService;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.lifecycle.DefaultEvoCodeLifecycle;
import eu.kalafatic.evocode.core.port.PortAllocator;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.server.EvoCodeApi;
import eu.kalafatic.evocode.server.EvoCodeHttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.osgi.framework.FrameworkUtil;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Independent EVO-Code configuration system tests. */
class EvoCodeConfigurationServiceTest {

    private static EvoCodeConfigurationService service(Path dir) {
        InMemoryConfigurationService core = new InMemoryConfigurationService(
                CoreConfiguration.defaults(dir));
        return new EvoCodeConfigurationService(dir, core, null);
    }

    @Test
    void builtInDefaultsOwnershipAndValidation(@TempDir Path tmp) throws Exception {
        EvoCodeConfigurationService svc = service(tmp);
        assertTrue(Files.isRegularFile(svc.configFile()));
        assertTrue(svc.configFile().startsWith(tmp.resolve("evo-code").resolve("config")));
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode snap = (ObjectNode) mapper.readTree(svc.snapshotJson());
        assertEquals("EVO-CODE", snap.path("owner").asText());
        assertEquals(1, snap.path("schemaVersion").asInt());
        assertEquals("DEFAULT", snap.path("activeProfile").asText());
        for (String section : new String[]{"providers", "models", "agents", "context",
                "generation", "tools", "orchestration", "permissions", "profiles"}) {
            assertTrue(snap.has(section), "missing section " + section);
        }
        for (String profile : new String[]{"DEFAULT", "ARCHITECTURE", "PROGRAMMING",
                "TESTING", "CODE_REVIEW", "LONG_RUNNING_AGENT", "MODEL_SPECIFIC"}) {
            assertTrue(snap.path("profiles").has(profile), "missing profile " + profile);
        }
        for (String role : new String[]{"ARCHITECT", "BUILD", "TESTER", "REVIEWER"}) {
            JsonNode a = snap.path("agents").path(role);
            assertTrue(a.isObject(), "missing agent " + role);
            if (!role.equals("BUILD")) {
                assertFalse(a.path("permissions").path("write").asBoolean(true),
                        role + " must be read-only by default");
                assertEquals("required", a.path("permissions").path("osWorkspaceIsolation").asText());
            }
        }
        JsonNode validation = mapper.readTree(svc.validateJson(svc.configurationJson()));
        assertTrue(validation.path("valid").asBoolean(), validation.toString());
        // No ENR configuration fields leaked into EVO-Code schema.
        assertFalse(snap.has("runtime"));
        assertFalse(snap.has("security"));
    }

    @Test
    void persistenceRevisionRollbackResetAndProfiles(@TempDir Path tmp) throws Exception {
        EvoCodeConfigurationService svc = service(tmp);
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode config = (ObjectNode) mapper.readTree(svc.configurationJson());
        long rev = config.path("revision").asLong(1);
        config.put("activeProfile", "ARCHITECTURE");
        ((ObjectNode) config.path("providers").path("enr")).put("requestTimeoutMs", 123456);
        ObjectNode saved = (ObjectNode) mapper.readTree(
                svc.saveJson(config.toString(), rev));
        assertTrue(saved.path("saved").asBoolean());
        assertEquals(rev + 1, saved.path("revision").asLong());
        // Restart persistence.
        EvoCodeConfigurationService reloaded = service(tmp);
        ObjectNode after = (ObjectNode) mapper.readTree(reloaded.configurationJson());
        assertEquals(rev + 1, after.path("revision").asLong());
        assertEquals("ARCHITECTURE", after.path("activeProfile").asText());
        assertEquals(123456, after.path("providers").path("enr").path("requestTimeoutMs").asInt());
        // Stale revision must not overwrite.
        assertThrows(IllegalStateException.class,
                () -> reloaded.saveJson(after.toString(), rev));
        // Backup + rollback.
        JsonNode backups = mapper.readTree(reloaded.backupsJson());
        assertTrue(backups.path("backups").size() >= 1);
        String id = backups.path("backups").get(0).path("id").asText();
        ObjectNode rolled = (ObjectNode) mapper.readTree(reloaded.rollbackJson(id));
        assertTrue(rolled.path("rolledBack").asBoolean());
        ObjectNode restored = (ObjectNode) mapper.readTree(reloaded.configurationJson());
        assertEquals("DEFAULT", restored.path("activeProfile").asText());
        assertEquals(300000, restored.path("providers").path("enr").path("requestTimeoutMs").asInt());
        // Custom profile + import/export + reset defaults.
        ObjectNode custom = (ObjectNode) mapper.readTree(reloaded.configurationJson());
        ObjectNode prof = custom.with("profiles").putObject("CUSTOM");
        prof.put("description", "custom");
        prof.put("builtIn", false);
        prof.putObject("overrides").putObject("generation").put("outputTokenBudget", 2048);
        custom.put("activeProfile", "CUSTOM");
        ObjectNode customSaved = (ObjectNode) mapper.readTree(
                reloaded.saveJson(custom.toString(), custom.path("revision").asLong()));
        assertTrue(customSaved.path("saved").asBoolean());
        ObjectNode effective = (ObjectNode) mapper.readTree(reloaded.effectiveJson());
        assertEquals(2048, effective.path("effective").path("generation").path("outputTokenBudget").asInt());
        String exported = reloaded.exportJson();
        assertTrue(exported.contains("exportMetadata"));
        ObjectNode reset = (ObjectNode) mapper.readTree(
                reloaded.resetJson(mapper.readTree(reloaded.configurationJson()).path("revision").asLong()));
        assertTrue(reset.path("reset").asBoolean());
        assertTrue(mapper.readTree(reloaded.backupsJson()).path("backups").size() >= 3);
        ObjectNode imported = (ObjectNode) mapper.readTree(exported);
        ObjectNode importedRes = (ObjectNode) mapper.readTree(
                reloaded.importJson(imported.toString(), mapper.readTree(reloaded.configurationJson()).path("revision").asLong()));
        assertTrue(importedRes.path("saved").asBoolean());
    }

    @Test
    void validationRejectsUnsafeReadOnlyAgentAndBadReservations(@TempDir Path tmp) throws Exception {
        EvoCodeConfigurationService svc = service(tmp);
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode bad = (ObjectNode) mapper.readTree(svc.configurationJson());
        ((ObjectNode) bad.path("agents").path("ARCHITECT").path("permissions")).put("write", true);
        ((ObjectNode) bad.path("context")).put("inputBudgetTokens", 999999);
        ((ObjectNode) bad.path("providers").path("enr")).put("endpoint", "");
        JsonNode validation = mapper.readTree(svc.validateJson(bad.toString()));
        assertFalse(validation.path("valid").asBoolean());
        assertTrue(validation.path("errorCount").asInt() >= 3);
        assertTrue(validation.toString().contains("ARCHITECT"));
        assertTrue(validation.toString().contains("providers.enr.endpoint"));
        assertTrue(validation.toString().contains("context.inputBudgetTokens"));
        long rev = mapper.readTree(svc.configurationJson()).path("revision").asLong(1);
        ObjectNode res = (ObjectNode) mapper.readTree(svc.saveJson(bad.toString(), rev));
        assertFalse(res.path("saved").asBoolean());
        assertEquals(rev, mapper.readTree(svc.configurationJson()).path("revision").asLong());
    }

    @Test
    void negotiationWithActualHttpRuntimeContract(@TempDir Path tmp) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpServer enr = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        enr.createContext("/api/v1/config/negotiate", exchange -> {
            byte[] request = exchange.getRequestBody().readAllBytes();
            JsonNode req = mapper.readTree(request);
            int required = req.path("requiredContext").asInt(0);
            ObjectNode out = mapper.createObjectNode();
            out.put("model", req.path("model").asText());
            out.put("requestedContext", required);
            boolean fits = required <= 32768;
            out.put("effectiveContext", Math.min(required, 32768));
            out.put("availableInputContext", Math.max(0, Math.min(required, 32768) - 4096));
            out.put("outputReservation", 4096);
            out.putArray("capabilities").add("chat").add("streaming").add("tool_calling").add("reasoning");
            if (fits) {
                out.put("status", "READY");
                out.put("reason", "Requested context and capabilities are available");
                out.putArray("conflicts");
            } else {
                out.put("status", "CONFLICT");
                out.put("reason", "Requested context exceeds ENR runtime maximum");
                ObjectNode c = out.putArray("conflicts").addObject();
                c.put("field", "context");
                c.put("owner", "ENR");
                c.put("requested", required);
                c.put("effective", 32768);
                c.put("message", "Requested context cannot be allocated; change ENR configuration");
            }
            byte[] bytes = out.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        enr.start();
        try {
            int port = enr.getAddress().getPort();
            EvoCodeConfigurationService svc = service(tmp);
            ObjectNode config = (ObjectNode) mapper.readTree(svc.configurationJson());
            ((ObjectNode) config.path("providers").path("enr")).put("endpoint",
                    "http://127.0.0.1:" + port);
            ObjectNode saved = (ObjectNode) mapper.readTree(
                    svc.saveJson(config.toString(), config.path("revision").asLong()));
            assertTrue(saved.path("saved").asBoolean());
            System.clearProperty("evo-code.enr.endpoint");
            ObjectNode ready = (ObjectNode) mapper.readTree(svc.negotiateJson(
                    "{\"model\":\"mimo-oracle\",\"requiredContext\":32768,\"reservedOutput\":4096}"));
            assertEquals("READY", ready.path("status").asText());
            assertEquals(32768, ready.path("effectiveContext").asInt());
            assertEquals(28672, ready.path("availableInputContext").asInt());
            assertEquals(24576, ready.path("harnessEffectiveInputContext").asInt());
            ObjectNode conflict = (ObjectNode) mapper.readTree(svc.negotiateJson(
                    "{\"model\":\"mimo-oracle\",\"requiredContext\":65536,\"reservedOutput\":4096}"));
            assertEquals("CONFLICT", conflict.path("status").asText());
            assertEquals("ENR", conflict.path("conflicts").get(0).path("owner").asText());
            assertTrue(conflict.toString().contains("change ENR configuration"));
        } finally {
            enr.stop(0);
        }
    }

    @Test
    void realHttpConfigApiAndSharedClientLifecycle(@TempDir Path tmp) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        InMemoryConfigurationService core = new InMemoryConfigurationService(
                CoreConfiguration.defaults(tmp));
        EvoCodeConfigurationService svc = new EvoCodeConfigurationService(tmp, core, null);

        // Real ENR-compatible HTTP negotiation endpoint for the provider interaction.
        HttpServer enr = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        enr.createContext("/api/v1/config/negotiate", exchange -> {
            JsonNode req = mapper.readTree(exchange.getRequestBody().readAllBytes());
            int required = req.path("requiredContext").asInt(0);
            ObjectNode out = mapper.createObjectNode();
            out.put("model", req.path("model").asText());
            out.put("requestedContext", required);
            out.put("effectiveContext", Math.min(required, 32768));
            out.put("availableInputContext", Math.max(0, Math.min(required, 32768) - 4096));
            out.put("outputReservation", 4096);
            out.putArray("capabilities").add("chat").add("streaming").add("tool_calling").add("reasoning");
            out.put("status", "READY");
            out.put("reason", "Requested context and capabilities are available");
            out.putArray("conflicts");
            byte[] bytes = out.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        enr.start();
        DefaultEvoCodeLifecycle lifecycle = new DefaultEvoCodeLifecycle();
        lifecycle.startAll();
        EvoCodeHttpServer server = null;
        String previousEnrEndpoint = System.getProperty("evo-code.enr.endpoint");
        System.clearProperty("evo-code.enr.endpoint");
        try {
            EvoCodeConfigurationService configured = svc;
            ObjectNode cfg = (ObjectNode) mapper.readTree(configured.configurationJson());
            ((ObjectNode) cfg.path("providers").path("enr")).put("endpoint",
                    "http://127.0.0.1:" + enr.getAddress().getPort());
            assertTrue(mapper.readTree(configured.saveJson(cfg.toString(),
                    cfg.path("revision").asLong(1))).path("saved").asBoolean());

            EvoCodeApi api = new EvoCodeApi(() -> null, () -> null, () -> null,
                    new DefaultProviderRegistry(), new DefaultToolRegistry(), null,
                    lifecycle, core, new InMemoryEventBus(null, t -> {}));
            api.setSystemConfigSupplier(() -> configured);
            int port = PortAllocator.allocate(49600, 100);
            server = new EvoCodeHttpServer("127.0.0.1", port, api);
            server.start(5000, false);
            EvoCodeApiClient client = new EvoCodeApiClient("http://127.0.0.1:" + port);

            // Shared client used by Web and RCP talks to the same EVO-Code config service.
            JsonNode snap = client.configurationSnapshot().get(15, TimeUnit.SECONDS);
            assertEquals("EVO-CODE", snap.path("owner").asText());
            assertEquals(2, snap.path("revision").asLong());
            ObjectNode editable = (ObjectNode) snap;
            for (String derived : new String[]{"defaults", "effective", "diagnostics", "validation",
                    "configDirectory", "configFile"}) {
                editable.remove(derived);
            }
            editable.put("activeProfile", "LONG_RUNNING_AGENT");
            JsonNode saved = client.saveConfiguration(editable, snap.path("revision").asLong())
                    .get(15, TimeUnit.SECONDS);
            assertTrue(saved.path("saved").asBoolean(), saved.toString());
            assertEquals(3, saved.path("revision").asLong());

            JsonNode validate = client.validateConfiguration(editable).get(15, TimeUnit.SECONDS);
            assertTrue(validate.path("valid").asBoolean(), validate.toString());

            // Negotiation over real HTTP while the ENR provider endpoint points at the stub.
            JsonNode negotiated = client.negotiateConfiguration(
                    mapper.readTree("{\"model\":\"mimo-oracle\",\"requiredContext\":32768,\"reservedOutput\":4096}"))
                    .get(15, TimeUnit.SECONDS);
            assertEquals("READY", negotiated.path("status").asText(), negotiated.toString());
            assertEquals(32768, negotiated.path("effectiveContext").asInt());
            assertEquals(24576, negotiated.path("harnessEffectiveInputContext").asInt());

            JsonNode exported = client.exportConfiguration().get(15, TimeUnit.SECONDS);
            assertTrue(exported.has("exportMetadata"));

            JsonNode backups = client.configurationBackups().get(15, TimeUnit.SECONDS);
            assertTrue(backups.path("backups").size() >= 1);
            String backupId = backups.path("backups").get(0).path("id").asText();
            JsonNode rolled = client.rollbackConfiguration(backupId).get(15, TimeUnit.SECONDS);
            assertTrue(rolled.path("rolledBack").asBoolean(), rolled.toString());
            JsonNode afterRollback = client.configurationSnapshot().get(15, TimeUnit.SECONDS);
            assertEquals("DEFAULT", afterRollback.path("activeProfile").asText());

            // PUT transport carries the JSON body through NanoHTTPD's content temp-file path.
            HttpClient direct = HttpClient.newHttpClient();
            String putBody = mapper.writeValueAsString(mapper.createObjectNode()
                    .<ObjectNode>set("configuration", mapper.readTree(afterRollback.toString()))
                    .put("expectedRevision", afterRollback.path("revision").asLong() + 99));
            HttpResponse<String> put = direct.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/api/v1/config/save"))
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(putBody)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(409, put.statusCode(), put.body());
            assertTrue(put.body().contains("CONFLICT"), put.body());
            assertTrue(put.body().contains("Configuration revision conflict"), put.body());
        } finally {
            if (server != null) server.stop();
            enr.stop(0);
            lifecycle.stop();
            if (previousEnrEndpoint == null) {
                System.clearProperty("evo-code.enr.endpoint");
            } else {
                System.setProperty("evo-code.enr.endpoint", previousEnrEndpoint);
            }
        }
    }

    @Test
    void webConfigurationAssetsDeliveredWithRequiredTabs() throws Exception {
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable");
        String html = readBundle(bundle, "web/config.html");
        String js = readBundle(bundle, "web/js/config.js");
        String css = readBundle(bundle, "web/css/config.css");
        assertNotNull(html);
        assertNotNull(js);
        assertNotNull(css);
        for (String tab : new String[]{"Overview", "Providers", "Models", "Agents", "Context",
                "Permissions", "Orchestration", "Profiles", "Diagnostics", "Configuration"}) {
            assertTrue(html.contains(tab), "missing configuration tab " + tab);
        }
        assertTrue(js.contains("/api/v1/config/negotiate"));
        assertTrue(js.contains("/api/v1/config/save"));
        assertTrue(js.contains("/api/v1/config/rollback"));
        assertTrue(css.contains(".evocfg-tabs"));
        String settings = readBundle(bundle, "web/settings.html");
        assertTrue(settings.contains("config.html"));
    }

    private static String readBundle(org.osgi.framework.Bundle bundle, String path) throws Exception {
        var url = bundle.getEntry(path);
        assertNotNull(url, "missing bundle resource " + path);
        try (InputStream in = url.openStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
