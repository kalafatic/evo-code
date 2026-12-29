package eu.kalafatic.evocode.tests.client;

import eu.kalafatic.evocode.client.BackendProbe;
import eu.kalafatic.evocode.client.ConnectionState;
import eu.kalafatic.evocode.client.EvoCodeApiException;
import eu.kalafatic.evocode.tests.config.MockHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Connection probe contract: the probe distinguishes connectivity, API availability,
 * API compatibility and backend readiness — a wrong endpoint (e.g. ENR) is reported
 * as an ERROR with the detected identity instead of producing HTTP 404 noise.
 */
class BackendProbeTest {

    private MockHttpServer mock;
    private BackendProbe probe;

    @BeforeEach
    void setUp() throws IOException {
        mock = MockHttpServer.start();
        probe = new BackendProbe();
    }

    @AfterEach
    void tearDown() {
        mock.close();
    }

    @Test
    void readyEvoCodeBackendIsReportedAsReady() throws Exception {
        mock.on("GET", "/api/v1/health", exchange -> mock.respond(exchange, 200,
                "{\"application\":\"EVO-CODE\",\"version\":\"2.6.12\",\"ready\":true,"
                        + "\"status\":\"UP\",\"stages\":{\"SERVER\":\"STARTED\"}}"));
        var result = probe.probe(mock.baseUrl()).get(10, TimeUnit.SECONDS);
        assertEquals(ConnectionState.READY, result.state());
        assertTrue(result.isEvoCode());
        assertEquals("EVO-CODE", result.identity().application());
        assertEquals("2.6.12", result.identity().version());
    }

    @Test
    void startingBackendIsReportedAsInitializing() throws Exception {
        mock.on("GET", "/api/v1/health", exchange -> mock.respond(exchange, 200,
                "{\"application\":\"EVO-CODE\",\"version\":\"2.6.12\",\"ready\":false,"
                        + "\"status\":\"UP\"}"));
        var result = probe.probe(mock.baseUrl()).get(10, TimeUnit.SECONDS);
        assertEquals(ConnectionState.INITIALIZING, result.state());
        assertTrue(result.isEvoCode());
    }

    @Test
    void degradedBackendIsReportedAsDegraded() throws Exception {
        mock.on("GET", "/api/v1/health", exchange -> mock.respond(exchange, 200,
                "{\"application\":\"EVO-CODE\",\"version\":\"2.6.12\",\"ready\":false,"
                        + "\"status\":\"DEGRADED\"}"));
        var result = probe.probe(mock.baseUrl()).get(10, TimeUnit.SECONDS);
        assertEquals(ConnectionState.DEGRADED, result.state());
    }

    @Test
    void wrongServiceIsReportedAsErrorWithDetectedIdentity() throws Exception {
        // ENR's native health endpoint: HTTP 200 but no EVO-Code identity fields
        mock.on("GET", "/api/v1/health", exchange -> mock.respond(exchange, 200,
                "{\"status\":\"healthy\",\"checks\":[]}"));
        var result = probe.probe(mock.baseUrl()).get(10, TimeUnit.SECONDS);
        assertEquals(ConnectionState.ERROR, result.state());
        assertFalse(result.isEvoCode());
        assertTrue(result.detail().contains("not an EVO-Code server"), result.detail());
    }

    @Test
    void endpointWithoutEvoCodeApiIsReportedAsError() throws Exception {
        mock.on("GET", "/api/v1/health", exchange -> mock.respond(exchange, 404,
                "{\"error\":{\"code\":\"NOT_FOUND\"}}"));
        var result = probe.probe(mock.baseUrl()).get(10, TimeUnit.SECONDS);
        assertEquals(ConnectionState.ERROR, result.state());
        assertTrue(result.detail().contains("does not provide the EVO-Code API"),
                result.detail());
    }

    @Test
    void unreachableEndpointIsReportedAsError() throws Exception {
        // port 1 on loopback: connection refused
        var result = probe.probe("http://127.0.0.1:1").get(15, TimeUnit.SECONDS);
        assertEquals(ConnectionState.ERROR, result.state());
        assertTrue(result.detail().contains("unreachable"), result.detail());
    }

    @Test
    void failureClassificationDrivesRetryPolicy() {
        assertEquals(BackendProbe.FailureClass.PERMANENT_CONTRACT,
                BackendProbe.classifyFailure(new EvoCodeApiException("NOT_FOUND",
                        "no route", 404)));
        assertEquals(BackendProbe.FailureClass.PERMANENT_CONTRACT,
                BackendProbe.classifyFailure(new EvoCodeApiException("METHOD_NOT_ALLOWED",
                        "use GET", 405)));
        assertEquals(BackendProbe.FailureClass.AUTHENTICATION,
                BackendProbe.classifyFailure(new EvoCodeApiException(
                        "AUTHENTICATION_FAILED", "token", 401)));
        assertEquals(BackendProbe.FailureClass.VALIDATION,
                BackendProbe.classifyFailure(new EvoCodeApiException("VALIDATION_FAILED",
                        "bad field", 400)));
        assertEquals(BackendProbe.FailureClass.TRANSIENT,
                BackendProbe.classifyFailure(new EvoCodeApiException("INTERNAL_ERROR",
                        "boom", 500)));
        assertEquals(BackendProbe.FailureClass.TRANSIENT,
                BackendProbe.classifyFailure(new java.io.IOException("connection refused")));
        assertEquals(BackendProbe.FailureClass.TRANSIENT,
                BackendProbe.classifyFailure(new java.net.ConnectException("refused")));
    }
}
