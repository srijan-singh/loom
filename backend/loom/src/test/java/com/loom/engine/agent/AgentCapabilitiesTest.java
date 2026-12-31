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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.auth.TokenGenerator;
import com.loom.engine.StateManager;
import com.loom.engine.WorkflowEngine;
import com.loom.engine.graph.GraphResolver;
import com.loom.storage.DatabaseManager;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.AgentRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkflowRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import com.loom.storage.repository.WorkspaceRepository;
import com.loom.transport.LocalServer;
import com.loom.transport.SSEManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Agent capabilities discovery and GET /agent/capabilities")
class AgentCapabilitiesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void parseOpenCodeMcpList_emptyAndConfigured() {
        String empty =
                """
                \u001B[0m
                ┌  MCP Servers
                │
                ▲  No MCP servers configured
                │
                └  Add servers with: opencode mcp add
                """;
        assertTrue(AgentCapabilityProbe.parseOpenCodeMcpList(empty).isEmpty());

        String configured =
                """
                ┌  MCP Servers
                │  \u001B[32m✓\u001B[0m  github   connected
                │       https://api.githubcopilot.com/mcp/
                │  ⚠  jira     needs_auth
                │  ✗  slack    failed
                │       Connection refused
                │  ●  figma    (disabled)
                └
                """;
        List<AgentCapabilities.McpServer> parsed =
                AgentCapabilityProbe.parseOpenCodeMcpList(configured);
        assertEquals(4, parsed.size());
        assertEquals(new AgentCapabilities.McpServer("github", "connected"), parsed.get(0));
        assertEquals(new AgentCapabilities.McpServer("jira", "needs_auth"), parsed.get(1));
        assertEquals(new AgentCapabilities.McpServer("slack", "failed"), parsed.get(2));
        assertEquals(new AgentCapabilities.McpServer("figma", "disabled"), parsed.get(3));
    }

    @Test
    void parseOpenCodeMcpList_multiWordStatuses() {
        String output =
                """
                ┌  MCP Servers
                │  ✓  github   connected (OAuth)
                │  ⚠  jira     needs authentication
                │  ⚠  linear   needs client registration
                │  ✓  plain    connected
                └
                """;
        List<AgentCapabilities.McpServer> parsed =
                AgentCapabilityProbe.parseOpenCodeMcpList(output);
        assertEquals(4, parsed.size());
        assertEquals(new AgentCapabilities.McpServer("github", "connected"), parsed.get(0));
        assertEquals(new AgentCapabilities.McpServer("jira", "needs_auth"), parsed.get(1));
        assertEquals(
                new AgentCapabilities.McpServer("linear", "needs_client_registration"),
                parsed.get(2));
        assertEquals(new AgentCapabilities.McpServer("plain", "connected"), parsed.get(3));
    }

    @Test
    void probeReflectsUpdatedCommandsAcrossDiscoverCalls() {
        AgentCapabilityProbe probe = new AgentCapabilityProbe("other", "other");
        assertEquals("unknown", probe.discover().source());

        probe.recordCommands(List.of(new AgentCapabilities.Command("review", "Review PR")));
        AgentCapabilities first = probe.discover();
        assertEquals("acp", first.source());
        assertEquals(1, first.commands().size());
        assertEquals("review", first.commands().get(0).name());

        probe.recordCommands(List.of(new AgentCapabilities.Command("lint", "Lint code")));
        AgentCapabilities second = probe.discover();
        assertEquals("acp", second.source());
        assertEquals("lint", second.commands().get(0).name());
    }

    @Test
    void claudeAndCodexReturnUnknown() {
        try (AcpAgentBackend claude = AcpAgentBackend.forAgent("claude", null);
                AcpAgentBackend codex = AcpAgentBackend.forAgent("codex", null)) {
            AgentCapabilities claudeCaps = claude.capabilities();
            assertEquals("claude", claudeCaps.agent());
            assertEquals("unknown", claudeCaps.source());
            assertTrue(claudeCaps.mcpServers().isEmpty());
            assertTrue(claudeCaps.commands().isEmpty());

            AgentCapabilities codexCaps = codex.capabilities();
            assertEquals("codex", codexCaps.agent());
            assertEquals("unknown", codexCaps.source());
            assertTrue(codexCaps.mcpServers().isEmpty());
            assertTrue(codexCaps.commands().isEmpty());
        }
    }

    @Test
    void routeReturnsUnknownWithoutBackendAndLiveWithMockBackend() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Path dbFile = Files.createTempFile("loom-caps-test-", ".db");
        dbFile.toFile().deleteOnExit();

        DatabaseManager db = new DatabaseManager(dbFile.toAbsolutePath().toString());
        AgentRepository agentRepo = new AgentRepository(db);
        WorkflowRepository workflowRepo = new WorkflowRepository(db);
        WorkspaceRepository workspaceRepo = new WorkspaceRepository(db);
        SessionRepository sessionRepo = new SessionRepository(db);
        AgentExecutionRepository execRepo = new AgentExecutionRepository(db);
        WorkspaceKnowledgeRepository knowledgeRepo = new WorkspaceKnowledgeRepository(db);
        SSEManager sse = new SSEManager();
        MockAgentBackend mock = new MockAgentBackend();
        AgentNodeExecutor exec =
                new AgentNodeExecutor(mock, sse, knowledgeRepo, execRepo, sessionRepo, agentRepo);
        WorkflowEngine engine =
                new WorkflowEngine(
                        exec,
                        new StateManager(execRepo),
                        new GraphResolver(),
                        sessionRepo,
                        workflowRepo,
                        execRepo,
                        sse,
                        knowledgeRepo);
        String token = TokenGenerator.generateToken();
        LocalServer server =
                new LocalServer(
                                token,
                                sse,
                                engine,
                                agentRepo,
                                sessionRepo,
                                execRepo,
                                workflowRepo,
                                workspaceRepo,
                                knowledgeRepo,
                                new GraphResolver())
                        .withAgentBackend(mock);
        server.start(port);
        try {
            HttpClient http = HttpClient.newHttpClient();
            HttpRequest req =
                    HttpRequest.newBuilder()
                            .uri(URI.create("http://127.0.0.1:" + port + "/agent/capabilities"))
                            .header("X-Loom-Token", token)
                            .GET()
                            .build();

            HttpResponse<String> unknownRes = http.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, unknownRes.statusCode());
            JsonNode unknownJson = MAPPER.readTree(unknownRes.body());
            assertEquals("mock", unknownJson.get("agent").asText());
            assertEquals("unknown", unknownJson.get("source").asText());
            assertEquals(0, unknownJson.get("mcpServers").size());
            assertEquals(0, unknownJson.get("commands").size());

            mock.setCapabilities(
                    new AgentCapabilities(
                            "opencode",
                            "cli",
                            List.of(new AgentCapabilities.McpServer("github", "connected")),
                            List.of(new AgentCapabilities.Command("review", "Review changes"))));

            HttpResponse<String> liveRes = http.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, liveRes.statusCode());
            JsonNode liveJson = MAPPER.readTree(liveRes.body());
            assertEquals("opencode", liveJson.get("agent").asText());
            assertEquals("cli", liveJson.get("source").asText());
            assertEquals("github", liveJson.get("mcpServers").get(0).get("name").asText());
            assertEquals("connected", liveJson.get("mcpServers").get(0).get("status").asText());
            assertEquals("review", liveJson.get("commands").get(0).get("name").asText());
            assertEquals(
                    "Review changes", liveJson.get("commands").get(0).get("description").asText());
        } finally {
            server.stop();
        }
    }
}
