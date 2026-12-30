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
package com.loom.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.auth.TokenGenerator;
import com.loom.domain.WorkspaceKnowledge;
import com.loom.engine.StateManager;
import com.loom.engine.WorkflowEngine;
import com.loom.engine.agent.AgentNodeExecutor;
import com.loom.engine.agent.MockAgentBackend;
import com.loom.engine.graph.GraphResolver;
import com.loom.storage.DatabaseManager;
import com.loom.storage.TestFixtures;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.AgentRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkflowRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import com.loom.storage.repository.WorkspaceRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** BVT for the template routes and the knowledge search, get and delete routes. */
@DisplayName("TemplateRoutes + knowledge routes BVT")
class TemplateKnowledgeRoutesBVT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String WS = TestFixtures.WORKSPACE_ID;

    private static int port;
    private static LocalServer server;
    private static Path dbFile;
    private static HttpClient http;
    private static String token;
    private static WorkspaceKnowledgeRepository knowledgeRepo;
    private static AgentRepository agentRepo;
    private static String otherWorkspaceId;

    @BeforeAll
    static void startServer() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        dbFile = Files.createTempFile("loom-template-bvt-", ".db");
        dbFile.toFile().deleteOnExit();

        DatabaseManager db = new DatabaseManager(dbFile.toAbsolutePath().toString());
        TestFixtures.load(db);

        agentRepo = new AgentRepository(db);
        WorkflowRepository workflowRepo = new WorkflowRepository(db);
        WorkspaceRepository workspaceRepo = new WorkspaceRepository(db);
        SessionRepository sessionRepo = new SessionRepository(db);
        AgentExecutionRepository execRepo = new AgentExecutionRepository(db);
        knowledgeRepo = new WorkspaceKnowledgeRepository(db);

        SSEManager sseManager = new SSEManager();
        AgentNodeExecutor agentNodeExecutor =
                new AgentNodeExecutor(
                        new MockAgentBackend(),
                        sseManager,
                        knowledgeRepo,
                        execRepo,
                        sessionRepo,
                        agentRepo);
        GraphResolver graphResolver = new GraphResolver();
        WorkflowEngine workflowEngine =
                new WorkflowEngine(
                        agentNodeExecutor,
                        new StateManager(execRepo),
                        graphResolver,
                        sessionRepo,
                        workflowRepo,
                        execRepo,
                        sseManager,
                        knowledgeRepo);

        token = TokenGenerator.generateToken();
        server =
                new LocalServer(
                        token,
                        sseManager,
                        workflowEngine,
                        agentRepo,
                        sessionRepo,
                        execRepo,
                        workflowRepo,
                        workspaceRepo,
                        knowledgeRepo,
                        graphResolver);
        server.start(port);
        http = HttpClient.newHttpClient();

        otherWorkspaceId =
                MAPPER.readTree(send("POST", "/workspaces", "{\"name\":\"Other\"}").body())
                        .path("id")
                        .asText();
    }

    @AfterAll
    static void stopServer() throws IOException {
        if (server != null) server.stop();
        if (dbFile != null) Files.deleteIfExists(dbFile);
    }

    private static HttpResponse<String> send(String method, String path, String body)
            throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "application/json")
                        .header("X-Loom-Token", token)
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> res) throws Exception {
        return MAPPER.readTree(res.body());
    }

    private static WorkspaceKnowledge knowledge(
            String workspaceId, String title, String content, long createdAt) {
        WorkspaceKnowledge k = new WorkspaceKnowledge();
        k.setWorkspaceId(workspaceId);
        k.setTitle(title);
        k.setContent(content);
        k.setCreatedAt(createdAt);
        knowledgeRepo.save(k);
        return k;
    }

    // ── templates ────────────────────────────────────────────────────────────

    @Test
    void listsBothTemplates() throws Exception {
        HttpResponse<String> res = send("GET", "/templates", null);
        assertEquals(200, res.statusCode());
        JsonNode arr = json(res);
        assertEquals(2, arr.size());
        JsonNode ux =
                arr.get(0).path("id").asText().equals("ux-designer") ? arr.get(0) : arr.get(1);
        assertEquals("GITHUB|JIRA", ux.path("requiredCapabilities").get(0).asText());
        assertEquals("SUPERVISOR", ux.path("workflowType").asText());
        assertTrue(ux.path("mandatoryNodes").isMissingNode());
    }

    @Test
    void getTemplateReturnsDefinitionOr404() throws Exception {
        JsonNode t = json(send("GET", "/templates/ux-designer", null));
        assertEquals(2, t.path("mandatoryNodes").size());
        assertEquals(
                "CAPABILITY",
                t.path("conditionalNodes").get(0).path("condition").path("type").asText());
        assertEquals(404, send("GET", "/templates/nope", null).statusCode());
    }

    @Test
    void assembleReturnsUnsavedWorkflowOr404() throws Exception {
        HttpResponse<String> res =
                send(
                        "POST",
                        "/templates/ux-designer/assemble",
                        "{\"capabilities\":[\"GITHUB\",\"FIGMA\"]}");
        assertEquals(200, res.statusCode());
        assertEquals(4, json(res).path("nodes").size());
        assertEquals(404, send("POST", "/templates/nope/assemble", "{}").statusCode());
        assertEquals(
                2,
                json(send("POST", "/templates/ux-designer/assemble", "{}")).path("nodes").size());
        assertEquals(
                200,
                send("POST", "/templates/developer/assemble", "{\"capabilities\":[]}")
                        .statusCode());
    }

    @Test
    void applyCreatesAgentsSavesAndLinksWorkflow() throws Exception {
        HttpResponse<String> res =
                send(
                        "POST",
                        "/templates/ux-designer/apply",
                        "{\"workspaceId\":\""
                                + WS
                                + "\",\"userContext\":{\"capabilities\":[\"GITHUB\"]}}");
        assertEquals(201, res.statusCode());
        JsonNode wf = json(res);
        assertEquals("TEMPLATE", wf.path("createdBy").asText());
        for (JsonNode n : wf.path("nodes")) {
            String agentId = n.path("agentDefinitionId").asText();
            assertTrue(agentRepo.findById(agentId).isPresent());
            assertEquals(n.path("label").asText(), agentRepo.findById(agentId).get().getName());
            assertNotNull(agentRepo.findById(agentId).get().getRoleDescription());
        }
        JsonNode linked = json(send("GET", "/workspaces/" + WS + "/workflows", null));
        boolean found = false;
        for (JsonNode w : linked) found |= w.path("id").asText().equals(wf.path("id").asText());
        assertTrue(found);
        assertEquals(200, send("GET", "/workflows/" + wf.path("id").asText(), null).statusCode());
    }

    @Test
    void applyChainHasNoAgentOnStartAndEnd() throws Exception {
        HttpResponse<String> res =
                send("POST", "/templates/developer/apply", "{\"workspaceId\":\"" + WS + "\"}");
        assertEquals(201, res.statusCode());
        JsonNode nodes = json(res).path("nodes");
        assertEquals(4, nodes.size());
        Set<String> ids = new HashSet<>();
        for (JsonNode n : nodes) {
            ids.add(n.path("id").asText());
            boolean boundary = n.path("nodeType").asText().matches("START|END");
            assertEquals(boundary, n.path("agentDefinitionId").isNull());
            if (!boundary) {
                assertTrue(agentRepo.findById(n.path("agentDefinitionId").asText()).isPresent());
            }
        }
        assertEquals(Set.of("start", "implementer", "reviewer", "end"), ids);
    }

    @Test
    void applyUnknownTemplateOrWorkspaceIs404() throws Exception {
        assertEquals(
                404,
                send("POST", "/templates/nope/apply", "{\"workspaceId\":\"" + WS + "\"}")
                        .statusCode());
        assertEquals(
                404,
                send("POST", "/templates/developer/apply", "{\"workspaceId\":\"missing\"}")
                        .statusCode());
        assertEquals(400, send("POST", "/templates/developer/apply", "{}").statusCode());
        assertEquals(400, send("POST", "/templates/developer/apply", "").statusCode());
        assertEquals(400, send("POST", "/templates/developer/apply", "null").statusCode());
    }

    // ── knowledge ────────────────────────────────────────────────────────────

    @Test
    void searchMatchesTitleOrContentCaseInsensitivelyNewestFirst() throws Exception {
        knowledge(otherWorkspaceId, "Figma audit", "older", 100);
        knowledge(otherWorkspaceId, "Notes", "uses FIGMA tokens", 300);
        knowledge(otherWorkspaceId, "Unrelated", "nothing here", 200);
        knowledge(WS, "Another workspace figma", "x", 400);

        HttpResponse<String> res =
                send("GET", "/workspaces/" + otherWorkspaceId + "/knowledge/search?q=figma", null);
        assertEquals(200, res.statusCode());
        JsonNode arr = json(res);
        assertEquals(2, arr.size());
        assertEquals("Notes", arr.get(0).path("title").asText());
        assertEquals("Figma audit", arr.get(1).path("title").asText());
    }

    @Test
    void searchTreatsLikeWildcardsAsLiterals() throws Exception {
        knowledge(otherWorkspaceId, "Growth", "up 100% this year", 10);
        knowledge(otherWorkspaceId, "Count", "100 items", 20);
        knowledge(otherWorkspaceId, "Snake", "a_b", 30);
        knowledge(otherWorkspaceId, "Plain", "axb", 40);

        JsonNode pct =
                json(
                        send(
                                "GET",
                                "/workspaces/" + otherWorkspaceId + "/knowledge/search?q=100%25",
                                null));
        assertEquals(1, pct.size());
        assertEquals("Growth", pct.get(0).path("title").asText());
        JsonNode underscore =
                json(
                        send(
                                "GET",
                                "/workspaces/" + otherWorkspaceId + "/knowledge/search?q=a_b",
                                null));
        assertEquals(1, underscore.size());
        assertEquals("Snake", underscore.get(0).path("title").asText());
    }

    @Test
    void searchRejectsBlankQueryAndUnknownWorkspace() throws Exception {
        assertEquals(
                400,
                send("GET", "/workspaces/" + WS + "/knowledge/search?q=%20", null).statusCode());
        assertEquals(
                400, send("GET", "/workspaces/" + WS + "/knowledge/search", null).statusCode());
        assertEquals(
                404, send("GET", "/workspaces/missing/knowledge/search?q=a", null).statusCode());
    }

    @Test
    void getAndDeleteOneEntryAre404AcrossWorkspaces() throws Exception {
        WorkspaceKnowledge k = knowledge(otherWorkspaceId, "Mine", "c", 1);
        String own = "/workspaces/" + otherWorkspaceId + "/knowledge/" + k.getId();
        String foreign = "/workspaces/" + WS + "/knowledge/" + k.getId();

        assertEquals(404, send("GET", foreign, null).statusCode());
        assertEquals(404, send("DELETE", foreign, null).statusCode());
        assertTrue(knowledgeRepo.findById(k.getId()).isPresent());

        HttpResponse<String> got = send("GET", own, null);
        assertEquals(200, got.statusCode());
        assertEquals("Mine", json(got).path("title").asText());
        assertTrue(json(got).has("agentDefinitionId") && json(got).has("sessionId"));

        assertEquals(204, send("DELETE", own, null).statusCode());
        assertEquals(404, send("GET", own, null).statusCode());
        assertEquals(404, send("DELETE", own, null).statusCode());
    }
}
