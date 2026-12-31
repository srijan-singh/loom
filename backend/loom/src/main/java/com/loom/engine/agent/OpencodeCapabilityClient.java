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

import lombok.extern.slf4j.Slf4j;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Writer;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Read-only view of what OpenCode 2.x knows about a project, taken from its HTTP API (D-016).
 *
 * <p>ACP cannot list MCP servers. This client starts a Loom-owned {@code opencode serve --stdio} on
 * loopback, protected by a random per-run password, and only ever sends {@code GET} requests: the
 * class has no method that can run a prompt, abort a turn or answer a permission request.
 *
 * <p>Every failure, and every version other than OpenCode 2.x, yields {@link Optional#empty()} so
 * the caller can fall back to the CLI probe. Capability discovery is best-effort.
 */
@Slf4j
class OpencodeCapabilityClient implements AutoCloseable {

    /** The only OpenCode major version whose HTTP API this client has been checked against. */
    static final int SUPPORTED_MAJOR = 2;

    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);
    private static final long VERSION_TIMEOUT_SECONDS = 5L;

    /**
     * The first request for a project only loads its configuration and returns an empty list (seen
     * on 2.7.0); the loaded list is there a moment later. Poll for it up to this long.
     */
    private static final long LOAD_TIMEOUT_MS = 2_000L;

    private static final long LOAD_POLL_MS = 100L;

    private static final String USER = "opencode";
    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.\\d+\\.\\d+");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String command;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build();
    private final Set<Path> loadedProjects = new HashSet<>();
    private boolean closed;
    private Process server;
    private URI baseUri;
    private String authorization;

    OpencodeCapabilityClient(String command) {
        this.command = command;
    }

    /**
     * Lists the MCP servers OpenCode reports for {@code project}.
     *
     * @return the servers, or empty when OpenCode is not a supported 2.x, the call failed, this
     *     client was closed, or the project's configuration had not finished loading (an empty list
     *     that is not known to be complete)
     */
    synchronized Optional<List<AgentCapabilities.McpServer>> mcpServers(Path project) {
        if (closed) {
            return Optional.empty();
        }
        try {
            if (!ensureServer()) {
                return Optional.empty();
            }
            String path =
                    "/api/mcp?location%5Bdirectory%5D="
                            + URLEncoder.encode(project.toString(), StandardCharsets.UTF_8);
            JsonNode data;
            if (loadedProjects.add(project)) {
                data = awaitLoaded(path);
                if (data.isArray() && data.isEmpty()) {
                    // Not proven complete. A later lookup may trust an empty list.
                    return Optional.empty();
                }
            } else {
                data = get(path).path("data");
            }
            if (!data.isArray()) {
                throw new IOException("unexpected response: no data array");
            }
            List<AgentCapabilities.McpServer> servers = new ArrayList<>();
            for (JsonNode node : data) {
                String name = node.path("name").asText("");
                if (!name.isBlank()) {
                    servers.add(
                            new AgentCapabilities.McpServer(
                                    name, node.path("status").path("status").asText("unknown")));
                }
            }
            return Optional.of(List.copyOf(servers));
        } catch (IOException e) {
            log.warn("OpenCode HTTP capability lookup failed: {}", e.getMessage());
            stopServer();
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopServer();
            return Optional.empty();
        }
    }

    /** Terminal: a closed client never starts or restarts the OpenCode server. */
    @Override
    public synchronized void close() {
        closed = true;
        stopServer();
    }

    /** Requests the list until it is non-empty, or {@link #LOAD_TIMEOUT_MS} has passed. */
    private JsonNode awaitLoaded(String path) throws IOException, InterruptedException {
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LOAD_TIMEOUT_MS);
        JsonNode data = get(path).path("data");
        while (data.isArray() && data.isEmpty() && System.nanoTime() < deadlineNs) {
            Thread.sleep(LOAD_POLL_MS);
            data = get(path).path("data");
        }
        return data;
    }

    // ── Server lifecycle ─────────────────────────────────────────────────────

    private boolean ensureServer() throws IOException, InterruptedException {
        if (server != null && server.isAlive()) {
            return true;
        }
        stopServer();
        if (!isSupportedVersion(installedMajorVersion())) {
            return false;
        }
        String password = randomPassword();
        authorization =
                "Basic "
                        + Base64.getEncoder()
                                .encodeToString(
                                        (USER + ":" + password).getBytes(StandardCharsets.UTF_8));
        ProcessBuilder builder = new ProcessBuilder(command, "serve", "--stdio");
        // OPENCODE_SERVER_PASSWORD is the name 1.x used; 2.x honours both.
        builder.environment().put("OPENCODE_PASSWORD", password);
        builder.environment().put("OPENCODE_SERVER_PASSWORD", password);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        server = builder.start();
        baseUri = readServerUrl(server);
        if (!isSupportedVersion(serverMajorVersion())) {
            stopServer();
            return false;
        }
        return true;
    }

    /**
     * {@code opencode --version}, checked before {@code serve} so a 1.x server is never started.
     */
    private int installedMajorVersion() throws IOException, InterruptedException {
        Process process =
                new ProcessBuilder(command, "--version").redirectErrorStream(true).start();
        try {
            CompletableFuture<byte[]> output =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    return process.getInputStream().readAllBytes();
                                } catch (IOException e) {
                                    throw new IllegalStateException(e);
                                }
                            });
            if (!process.waitFor(VERSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IOException("opencode --version timed out");
            }
            return majorVersion(
                    new String(
                            output.get(VERSION_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                            StandardCharsets.UTF_8));
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("could not read opencode --version", e);
        } finally {
            process.destroyForcibly();
        }
    }

    private int serverMajorVersion() throws IOException, InterruptedException {
        return majorVersion(get("/api/info").path("version").asText(""));
    }

    private static boolean isSupportedVersion(int major) {
        if (major != SUPPORTED_MAJOR) {
            log.info(
                    "OpenCode major version {} is not {}; using the CLI probe",
                    major,
                    SUPPORTED_MAJOR);
            return false;
        }
        return true;
    }

    static int majorVersion(String text) {
        Matcher matcher = VERSION.matcher(text == null ? "" : text);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    /** Reads the {@code {"url": ...}} line {@code --stdio} prints, and keeps stdout drained. */
    private static URI readServerUrl(Process process) throws IOException, InterruptedException {
        BufferedReader reader =
                new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        CompletableFuture<String> line =
                CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return reader.readLine();
                            } catch (IOException e) {
                                throw new IllegalStateException(e);
                            }
                        });
        try {
            String first = line.get(STARTUP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (first == null) {
                throw new IOException("opencode serve exited before printing its address");
            }
            URI uri = URI.create(MAPPER.readTree(first).path("url").asText(""));
            if (!isLoopback(uri)) {
                throw new IOException("opencode serve is not on loopback: " + uri.getHost());
            }
            Thread drain =
                    new Thread(
                            () -> {
                                try {
                                    reader.transferTo(Writer.nullWriter());
                                } catch (IOException ignored) {
                                    // the server went away; nothing left to drain
                                }
                            },
                            "opencode-serve-stdout");
            drain.setDaemon(true);
            drain.start();
            return uri;
        } catch (ExecutionException | TimeoutException | IllegalArgumentException e) {
            throw new IOException("opencode serve did not report an address", e);
        }
    }

    private static boolean isLoopback(URI uri) {
        String host = uri.getHost();
        return "127.0.0.1".equals(host) || "localhost".equals(host) || "[::1]".equals(host);
    }

    private void stopServer() {
        Process active = server;
        server = null;
        baseUri = null;
        loadedProjects.clear();
        if (active == null) {
            return;
        }
        try {
            OutputStream stdin = active.getOutputStream();
            stdin.close(); // --stdio exits when its stdin closes
        } catch (IOException ignored) {
            // already gone
        }
        try {
            if (!active.waitFor(2, TimeUnit.SECONDS)) {
                active.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            active.destroyForcibly();
        }
    }

    // ── HTTP (GET only) ──────────────────────────────────────────────────────

    private JsonNode get(String pathAndQuery) throws IOException, InterruptedException {
        HttpRequest request =
                HttpRequest.newBuilder(baseUri.resolve(pathAndQuery))
                        .timeout(HTTP_TIMEOUT)
                        .header("Authorization", authorization)
                        .GET()
                        .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("GET " + pathAndQuery + " returned " + response.statusCode());
        }
        return MAPPER.readTree(response.body());
    }

    private static String randomPassword() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
