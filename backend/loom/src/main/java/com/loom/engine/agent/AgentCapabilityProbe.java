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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.agentclientprotocol.sdk.spec.AcpSchema.AvailableCommandsUpdate;

/**
 * Discovers live agent capabilities with a short in-memory cache and request de-duplication so
 * concurrent callers do not spawn duplicate CLI processes.
 */
@Slf4j
class AgentCapabilityProbe {

    private static final long CACHE_TTL_MS = 12_000L;
    private static final long CLI_TIMEOUT_SECONDS = 5L;
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\\x1B\\[[0-9;]*[A-Za-z]");

    private final String agentType;
    private final String command;
    private final Object lock = new Object();
    private volatile List<AgentCapabilities.Command> latestCommands = List.of();
    private AgentCapabilities cached;
    private long cachedUntilMs;
    private CompletableFuture<AgentCapabilities> inFlight;

    AgentCapabilityProbe(String agentType, String command) {
        this.agentType = agentType == null || agentType.isBlank() ? "unknown" : agentType;
        this.command = command;
    }

    void recordCommands(AvailableCommandsUpdate update) {
        List<AgentCapabilities.Command> parsed =
                update.availableCommands() == null
                        ? List.of()
                        : update.availableCommands().stream()
                                .map(c -> new AgentCapabilities.Command(c.name(), c.description()))
                                .toList();
        latestCommands = parsed;
        synchronized (lock) {
            cached = null;
        }
    }

    AgentCapabilities discover() {
        List<AgentCapabilities.Command> commands = latestCommands;
        CompletableFuture<AgentCapabilities> joinable = null;
        CompletableFuture<AgentCapabilities> owner = null;
        synchronized (lock) {
            long now = System.currentTimeMillis();
            if (cached != null && now < cachedUntilMs) {
                return cached;
            }
            if (inFlight != null) {
                joinable = inFlight;
            } else {
                owner = new CompletableFuture<>();
                inFlight = owner;
            }
        }
        if (joinable != null) {
            return joinable.join();
        }
        AgentCapabilities result;
        try {
            result = fetch(commands);
        } catch (RuntimeException e) {
            log.warn("Failed to discover capabilities for {}: {}", agentType, e.getMessage());
            result = AgentCapabilities.unknown(agentType);
        }
        synchronized (lock) {
            cached = result;
            cachedUntilMs = System.currentTimeMillis() + CACHE_TTL_MS;
            inFlight = null;
        }
        owner.complete(result);
        return result;
    }

    private AgentCapabilities fetch(List<AgentCapabilities.Command> cmds) {
        if ("opencode".equals(agentType)) {
            List<AgentCapabilities.McpServer> servers = runOpenCodeMcpList();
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

    private List<AgentCapabilities.McpServer> runOpenCodeMcpList() {
        Process process = null;
        try {
            process = new ProcessBuilder(command, "mcp", "list").redirectErrorStream(true).start();
            boolean finished = process.waitFor(CLI_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                log.warn("opencode mcp list timed out after {}s", CLI_TIMEOUT_SECONDS);
                return null;
            }
            if (process.exitValue() != 0) {
                log.warn("opencode mcp list exited with code {}", process.exitValue());
                return null;
            }
            String output =
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return parseOpenCodeMcpList(output);
        } catch (IOException e) {
            log.warn("Failed to run opencode mcp list: {}", e.getMessage());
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
            line = line.replaceFirst("^[●○✓✗•\\-*]+\\s*", "").trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\s+");
            String name = parts[0].replaceAll(":$", "");
            if (name.isEmpty()) {
                continue;
            }
            String status =
                    parts.length > 1
                            ? parts[parts.length - 1]
                                    .replaceAll("^[(\\[{]+|[)\\]}]+$", "")
                                    .toLowerCase(Locale.ROOT)
                            : "unknown";
            servers.add(new AgentCapabilities.McpServer(name, status));
        }
        return List.copyOf(servers);
    }
}
