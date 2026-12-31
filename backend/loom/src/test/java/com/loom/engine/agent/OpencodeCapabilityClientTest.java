/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.loom.engine.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Drives {@link OpencodeCapabilityClient} with a shell script standing in for {@code opencode} and
 * a JDK HTTP server standing in for its API.
 */
@DisplayName("OpencodeCapabilityClient: read-only OpenCode 2.x capability lookup")
class OpencodeCapabilityClientTest {

    private static final String MCP_BODY =
            "{\"location\":{\"directory\":\"/p\"},\"data\":["
                    + "{\"name\":\"github\",\"status\":{\"status\":\"connected\"}},"
                    + "{\"name\":\"slack\",\"status\":{\"status\":\"failed\",\"error\":\"x\"}},"
                    + "{\"name\":\"figma\",\"status\":{\"status\":\"disabled\"}}]}";
    private static final String EMPTY_BODY = "{\"location\":{\"directory\":\"/p\"},\"data\":[]}";

    @TempDir Path tmp;

    private HttpServer api;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger mcpCalls = new AtomicInteger();
    private volatile int mcpStatus = 200;
    private volatile boolean alwaysEmpty;
    private volatile String serverVersion = "2.7.0";
    private OpencodeCapabilityClient client;

    @BeforeEach
    void startApi() throws IOException {
        Assumptions.assumeFalse(
                System.getProperty("os.name").toLowerCase().contains("win"),
                "the fake opencode is a shell script");
        api = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/api/info", this::handleInfo);
        api.createContext("/api/mcp", this::handleMcp);
        api.start();
    }

    @AfterEach
    void stop() {
        if (client != null) {
            client.close();
        }
        if (api != null) {
            api.stop(0);
        }
    }

    @Test
    @DisplayName("lists MCP servers over authenticated GETs, ignoring the empty first load")
    void listsServers() throws Exception {
        client = new OpencodeCapabilityClient(fakeOpencode("v2.7.0"));

        Optional<List<AgentCapabilities.McpServer>> servers = client.mcpServers(Path.of("/p"));

        assertEquals(
                List.of(
                        new AgentCapabilities.McpServer("github", "connected"),
                        new AgentCapabilities.McpServer("slack", "failed"),
                        new AgentCapabilities.McpServer("figma", "disabled")),
                servers.orElseThrow());
        assertEquals(2, mcpCalls.get(), "first call warms the project, second is used");
        assertTrue(requests.stream().allMatch(r -> r.startsWith("GET ")), requests.toString());
        assertTrue(
                requests.stream().anyMatch(r -> r.contains("location[directory]=/p")),
                requests.toString());

        client.mcpServers(Path.of("/p"));
        assertEquals(3, mcpCalls.get(), "a warmed project needs one call, not two");
    }

    @Test
    @DisplayName("does not start a server for OpenCode 1.x")
    void skipsUnsupportedMajor() throws Exception {
        client = new OpencodeCapabilityClient(fakeOpencode("1.19.6"));

        assertTrue(client.mcpServers(Path.of("/p")).isEmpty());
        assertFalse(Files.exists(tmp.resolve("served")), "serve must not run for 1.x");
        assertTrue(requests.isEmpty());
    }

    @Test
    @DisplayName("refuses a server that reports another major version")
    void refusesServerReportingOtherMajor() throws Exception {
        serverVersion = "3.0.0";
        client = new OpencodeCapabilityClient(fakeOpencode("v2.7.0"));

        assertTrue(client.mcpServers(Path.of("/p")).isEmpty());
        assertEquals(0, mcpCalls.get());
    }

    @Test
    @DisplayName("falls back (empty) when the API fails or the binary is missing")
    void failsSafe() throws Exception {
        mcpStatus = 500;
        client = new OpencodeCapabilityClient(fakeOpencode("v2.7.0"));
        assertTrue(client.mcpServers(Path.of("/p")).isEmpty());

        OpencodeCapabilityClient missing = new OpencodeCapabilityClient("/no/such/opencode");
        assertTrue(missing.mcpServers(Path.of("/p")).isEmpty());
        missing.close();
    }

    @Test
    @DisplayName("close() ends the server process by closing its stdin")
    void closeStopsServer() throws Exception {
        client = new OpencodeCapabilityClient(fakeOpencode("v2.7.0"));
        client.mcpServers(Path.of("/p"));
        long pid = Long.parseLong(Files.readString(tmp.resolve("pid")).trim());
        assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));

        client.close();

        long deadline = System.currentTimeMillis() + 5_000;
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    @DisplayName("close() is terminal: a closed client never starts the server again")
    void closeIsTerminal() throws Exception {
        client = new OpencodeCapabilityClient(fakeOpencode("v2.7.0"));
        client.close();

        assertTrue(client.mcpServers(Path.of("/p")).isEmpty());
        assertFalse(Files.exists(tmp.resolve("served")), "serve must not run after close()");
    }

    @Test
    @DisplayName("an empty first load is not authoritative; a later lookup may trust it")
    void emptyFirstLoadIsNotComplete() throws Exception {
        alwaysEmpty = true;
        client = new OpencodeCapabilityClient(fakeOpencode("v2.7.0"));

        assertTrue(client.mcpServers(Path.of("/p")).isEmpty(), "still loading: no answer");
        assertEquals(List.of(), client.mcpServers(Path.of("/p")).orElseThrow());
    }

    @Test
    @DisplayName("probe reports source http, and falls back when the client has no answer")
    void probeUsesHttpThenFallsBack() throws Exception {
        client = new OpencodeCapabilityClient(fakeOpencode("v2.7.0"));
        AgentCapabilityProbe viaHttp =
                new AgentCapabilityProbe("opencode", "/no/such/opencode", client);
        AgentCapabilities caps = viaHttp.discover(Path.of("/p"));
        assertEquals("http", caps.source());
        assertEquals(3, caps.mcpServers().size());

        OpencodeCapabilityClient old = new OpencodeCapabilityClient(fakeOpencode("1.19.6"));
        AgentCapabilityProbe fallback =
                new AgentCapabilityProbe("opencode", "/no/such/opencode", old);
        AgentCapabilities unknown = fallback.discover(Path.of("/p"));
        assertEquals("unknown", unknown.source(), "no CLI either, so nothing is reported");
        old.close();
    }

    @Test
    void majorVersionParsing() {
        assertEquals(2, OpencodeCapabilityClient.majorVersion("opencode v2.7.0\n"));
        assertEquals(1, OpencodeCapabilityClient.majorVersion("1.19.6"));
        assertEquals(-1, OpencodeCapabilityClient.majorVersion("garbage"));
        assertEquals(-1, OpencodeCapabilityClient.majorVersion(null));
    }

    // ── fakes ────────────────────────────────────────────────────────────────

    /** A script that behaves like {@code opencode --version} and {@code opencode serve --stdio}. */
    private String fakeOpencode(String version) throws IOException {
        Path script = tmp.resolve("opencode");
        Files.writeString(
                script,
                "#!/bin/sh\n"
                        + "if [ \"$1\" = \"--version\" ]; then echo \"opencode "
                        + version
                        + "\"; exit 0; fi\n"
                        + "echo $$ > '"
                        + tmp.resolve("pid")
                        + "'\n"
                        + "touch '"
                        + tmp.resolve("served")
                        + "'\n"
                        + "printf '%s' \"$OPENCODE_PASSWORD\" > '"
                        + tmp.resolve("password")
                        + "'\n"
                        + "echo '{\"url\":\"http://127.0.0.1:"
                        + api.getAddress().getPort()
                        + "\"}'\n"
                        + "exec cat > /dev/null\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        return script.toString();
    }

    private void handleInfo(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
        reply(exchange, 200, "{\"version\":\"" + serverVersion + "\"}");
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        requests.add(
                exchange.getRequestMethod()
                        + " "
                        + URLDecoder.decode(
                                exchange.getRequestURI().toString(), StandardCharsets.UTF_8));
        int call = mcpCalls.incrementAndGet();
        if (mcpStatus != 200) {
            reply(exchange, mcpStatus, "{}");
        } else {
            reply(exchange, 200, alwaysEmpty || call == 1 ? EMPTY_BODY : MCP_BODY);
        }
    }

    /** Rejects any request that lacks the per-run password the script was started with. */
    private boolean authorized(HttpExchange exchange) throws IOException {
        String password;
        try {
            password = Files.readString(tmp.resolve("password"));
        } catch (IOException e) {
            password = "";
        }
        String expected =
                "Basic "
                        + Base64.getEncoder()
                                .encodeToString(
                                        ("opencode:" + password).getBytes(StandardCharsets.UTF_8));
        if (password.length() < 16
                || !expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            reply(exchange, 401, "{}");
            return false;
        }
        return true;
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
