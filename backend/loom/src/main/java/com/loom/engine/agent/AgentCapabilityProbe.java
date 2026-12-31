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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.loom.LoomEnv;

/**
 * Discovers live agent capabilities with a short in-memory cache and request de-duplication so
 * concurrent callers do not spawn duplicate CLI processes.
 */
@Slf4j
class AgentCapabilityProbe {

    private static final long CACHE_TTL_MS = 12_000L;
    private static final long CLI_TIMEOUT_SECONDS = 5L;
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\\x1B\\[[0-9;]*[A-Za-z]");
    private static final Pattern STATUS_ROW =
            Pattern.compile("^[●○✓✗⚠•\\-*]+(?:[●○✓✗⚠•\\-*\\s]*)(.+)$");

    private final String agentType;
    private final String command;
    private final OpencodeCapabilityClient httpClient;
    private final Object lock = new Object();
    private List<AgentCapabilities.Command> latestCommands = List.of();
    private long commandGeneration;
    private AgentCapabilities cached;
    private Path cachedDir;
    private long cachedUntilMs;
    private CompletableFuture<AgentCapabilities> inFlight;
    private Path inFlightDir;

    AgentCapabilityProbe(String agentType, String command) {
        this(
                agentType,
                command,
                "opencode".equals(agentType) ? new OpencodeCapabilityClient(command) : null);
    }

    AgentCapabilityProbe(String agentType, String command, OpencodeCapabilityClient httpClient) {
        this.agentType = agentType == null || agentType.isBlank() ? "unknown" : agentType;
        this.command = command;
        this.httpClient = httpClient;
    }

    /** Stops the OpenCode server started for capability discovery, if any. */
    void close() {
        if (httpClient != null) {
            httpClient.close();
        }
    }

    void recordCommands(List<AgentCapabilities.Command> commands) {
        List<AgentCapabilities.Command> copy = commands == null ? List.of() : List.copyOf(commands);
        synchronized (lock) {
            latestCommands = copy;
            commandGeneration++;
            cached = null;
        }
    }

    AgentCapabilities discover() {
        return discover(null);
    }

    AgentCapabilities discover(Path workingDir) {
        Path effectiveDir = resolveWorkingDir(workingDir);
        CompletableFuture<AgentCapabilities> joinable = null;
        CompletableFuture<AgentCapabilities> owner = null;
        List<AgentCapabilities.Command> commandsSnapshot;
        long generationSnapshot;

        synchronized (lock) {
            long now = System.currentTimeMillis();
            if (cached != null && now < cachedUntilMs && Objects.equals(cachedDir, effectiveDir)) {
                return cached;
            }
            if (inFlight != null && Objects.equals(inFlightDir, effectiveDir)) {
                joinable = inFlight;
            } else {
                owner = new CompletableFuture<>();
                inFlight = owner;
                inFlightDir = effectiveDir;
            }
            commandsSnapshot = latestCommands;
            generationSnapshot = commandGeneration;
        }
        if (joinable != null) {
            return joinable.join();
        }
        AgentCapabilities result;
        try {
            result = fetch(commandsSnapshot, effectiveDir);
        } catch (RuntimeException e) {
            log.warn("Failed to discover capabilities for {}: {}", agentType, e.getMessage());
            result = AgentCapabilities.unknown(agentType);
        }
        synchronized (lock) {
            if (commandGeneration == generationSnapshot) {
                cached = result;
                cachedDir = effectiveDir;
                cachedUntilMs = System.currentTimeMillis() + CACHE_TTL_MS;
            } else {
                // Commands updated while probing: return fresh commands and leave cache empty.
                result =
                        new AgentCapabilities(
                                result.agent(),
                                result.source(),
                                result.mcpServers(),
                                latestCommands);
            }
            if (inFlight == owner) {
                inFlight = null;
                inFlightDir = null;
            }
        }
        owner.complete(result);
        return result;
    }

    private static Path resolveWorkingDir(Path workingDir) {
        if (workingDir != null) {
            return workingDir.toAbsolutePath().normalize();
        }
        String envRoot = LoomEnv.LOOM_REPO_ROOT.get();
        if (envRoot != null && !envRoot.isBlank()) {
            return Path.of(envRoot).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
    }

    private AgentCapabilities fetch(List<AgentCapabilities.Command> cmds, Path workingDir) {
        if ("opencode".equals(agentType)) {
            // OpenCode 2.x HTTP first (D-016); the CLI parse covers every other case.
            List<AgentCapabilities.McpServer> viaHttp =
                    httpClient == null ? null : httpClient.mcpServers(workingDir).orElse(null);
            if (viaHttp != null) {
                return new AgentCapabilities(agentType, "http", viaHttp, cmds);
            }
            List<AgentCapabilities.McpServer> servers = runOpenCodeMcpList(workingDir);
            if (servers != null) {
                return new AgentCapabilities(agentType, "cli", servers, cmds);
            }
            if (!cmds.isEmpty()) {
                return new AgentCapabilities(agentType, "acp", List.of(), cmds);
            }
            return AgentCapabilities.unknown(agentType);
        }
        // Claude Code and Codex CLIs are not verified in v1; report unknown.
        if ("claude".equals(agentType) || "codex".equals(agentType)) {
            return AgentCapabilities.unknown(agentType);
        }
        if (!cmds.isEmpty()) {
            return new AgentCapabilities(agentType, "acp", List.of(), cmds);
        }
        return AgentCapabilities.unknown(agentType);
    }

    private List<AgentCapabilities.McpServer> runOpenCodeMcpList(Path workingDir) {
        Process process = null;
        try {
            long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLI_TIMEOUT_SECONDS);
            process =
                    new ProcessBuilder(command, "mcp", "list")
                            .directory(workingDir.toFile())
                            .redirectErrorStream(true)
                            .start();
            Process started = process;
            CompletableFuture<byte[]> outputFuture =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    return started.getInputStream().readAllBytes();
                                } catch (IOException e) {
                                    throw new RuntimeException(e);
                                }
                            });
            long remainingMs =
                    Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
            boolean finished = process.waitFor(remainingMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                outputFuture.cancel(true);
                log.warn("opencode mcp list timed out after {}s", CLI_TIMEOUT_SECONDS);
                return null;
            }
            long outputRemainingMs =
                    Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
            byte[] bytes = outputFuture.get(outputRemainingMs, TimeUnit.MILLISECONDS);
            if (process.exitValue() != 0) {
                log.warn("opencode mcp list exited with code {}", process.exitValue());
                return null;
            }
            return parseOpenCodeMcpList(new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException | ExecutionException e) {
            log.warn("Failed to run opencode mcp list: {}", e.getMessage());
            return null;
        } catch (TimeoutException e) {
            if (process != null) {
                process.destroyForcibly();
            }
            log.warn("opencode mcp list output timed out after {}s", CLI_TIMEOUT_SECONDS);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return null;
        }
    }

    static List<AgentCapabilities.McpServer> parseOpenCodeMcpList(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        String clean = ANSI_ESCAPE.matcher(output).replaceAll("");
        List<AgentCapabilities.McpServer> servers = new ArrayList<>();
        for (String rawLine : clean.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()
                    || line.startsWith("┌")
                    || line.startsWith("└")
                    || line.startsWith("▲")) {
                continue;
            }
            if (line.startsWith("│")) {
                line = line.substring(1).trim();
            }
            if (line.isEmpty()
                    || line.startsWith("MCP Servers")
                    || line.startsWith("No MCP servers configured")
                    || line.startsWith("Add servers with:")) {
                continue;
            }
            Matcher row = STATUS_ROW.matcher(line);
            if (!row.matches()) {
                continue;
            }
            String content = row.group(1).trim();
            if (content.isEmpty()) {
                continue;
            }
            String[] parts = content.split("\\s+");
            String name = parts[0].replaceAll(":$", "");
            if (name.isEmpty()) {
                continue;
            }
            servers.add(new AgentCapabilities.McpServer(name, statusOf(content, parts)));
        }
        return List.copyOf(servers);
    }

    /** Maps OpenCode's multi-word status phrases first, then falls back to the last token. */
    private static String statusOf(String content, String[] parts) {
        if (parts.length < 2) {
            return "unknown";
        }
        String rest = content.substring(parts[0].length()).trim().toLowerCase(Locale.ROOT);
        if (rest.contains("needs client registration")) {
            return "needs_client_registration";
        }
        if (rest.contains("needs authentication")) {
            return "needs_auth";
        }
        if (rest.startsWith("connected")) {
            return "connected";
        }
        return parts[parts.length - 1]
                .replaceAll("^[(\\[{]+|[)\\]}]+$", "")
                .toLowerCase(Locale.ROOT);
    }
}
