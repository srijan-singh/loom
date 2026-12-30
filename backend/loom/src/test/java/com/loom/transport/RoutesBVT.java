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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.auth.TokenGenerator;
import com.loom.domain.SessionStatus;
import com.loom.engine.StateManager;
import com.loom.engine.WorkflowEngine;
import com.loom.engine.agent.AgentNodeExecutor;
import com.loom.engine.agent.MockAgentBackend;
import com.loom.engine.graph.GraphResolver;
import com.loom.storage.DatabaseManager;
import com.loom.storage.TestFixtures;
import com.loom.storage.repository.*;
import com.loom.transport.util.TestSSEClient;
import org.junit.jupiter.api.*;

/**
 * End-to-end BVT covering:
 *
 * <ul>
 *   <li>CRUD routes for Agents, Sessions
 *   <li>Full execution loop via POST /sessions/{id}/run using MockAgentBackend
 *   <li>SSE event ordering: SESSION_STARTED → AGENT_TOKEN(s) → AGENT_REPORT_WRITTEN →
 *       SESSION_COMPLETED
 * </ul>
 */
@DisplayName("Routes + AgentNodeExecutor BVT")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RoutesBVT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static int port;
    private static LocalServer server;
    private static SSEManager sseManager;
    private static Path dbFile;
    private static HttpClient http;
    private static String TOKEN;

    // repositories exposed for direct verification
    private static AgentExecutionRepository execRepo;
    private static WorkspaceKnowledgeRepository knowledgeRepo;
    private static SessionRepository sessionRepo;

    @BeforeAll
    static void startServer() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        dbFile = Files.createTempFile("loom-routes-bvt-", ".db");
        dbFile.toFile().deleteOnExit();

        DatabaseManager db = new DatabaseManager(dbFile.toAbsolutePath().toString());
        TestFixtures.load(db);

        AgentRepository agentRepo = new AgentRepository(db);
        WorkflowRepository workflowRepo = new WorkflowRepository(db);
        WorkspaceRepository workspaceRepo = new WorkspaceRepository(db);
        sessionRepo = new SessionRepository(db);
        execRepo = new AgentExecutionRepository(db);
        knowledgeRepo = new WorkspaceKnowledgeRepository(db);

        sseManager = new SSEManager();
        AgentNodeExecutor agentNodeExecutor =
                new AgentNodeExecutor(
                                new MockAgentBackend(),
                                sseManager,
                                knowledgeRepo,
                                execRepo,
                                sessionRepo,
                                agentRepo)
                        .withRepoRoot("/repo");

        GraphResolver graphResolver = new GraphResolver();
        StateManager stateManager = new StateManager(execRepo);
        WorkflowEngine workflowEngine =
                new WorkflowEngine(
                        agentNodeExecutor,
                        stateManager,
                        graphResolver,
                        sessionRepo,
                        workflowRepo,
                        execRepo,
                        sseManager,
                        knowledgeRepo);

        TOKEN = TokenGenerator.generateToken();
        server =
                new LocalServer(
                        TOKEN,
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
    }

    @AfterAll
    static void stopServer() throws IOException {
        if (server != null) server.stop();
        if (dbFile != null) Files.deleteIfExists(dbFile);
    }

    // ── helper ─────────────────────────────────────────────────────────────────

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + path))
                        .header("X-Loom-Token", TOKEN)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "application/json")
                        .header("X-Loom-Token", TOKEN)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> put(String path, String body) throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "application/json")
                        .header("X-Loom-Token", TOKEN)
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + path))
                        .header("X-Loom-Token", TOKEN)
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    // ── 2. Agent CRUD ──────────────────────────────────────────────────────────

    @Test
    @Order(4)
    @DisplayName("GET /agents returns list including fixture agent")
    void agentGetAll() throws Exception {
        HttpResponse<String> res = get("/agents");
        assertEquals(200, res.statusCode());
        JsonNode arr = MAPPER.readTree(res.body());
        assertTrue(arr.isArray() && arr.size() >= 1);
    }

    @Test
    @Order(5)
    @DisplayName("POST /agents creates agent; GET /agents/{id} returns it; DELETE removes it")
    void agentCrud() throws Exception {
        // create
        HttpResponse<String> create =
                post("/agents", "{\"name\":\"My Agent\",\"roleDescription\":\"A helpful agent\"}");
        assertEquals(201, create.statusCode());
        JsonNode created = MAPPER.readTree(create.body());
        String id = created.path("id").asText();
        assertFalse(id.isBlank());
        assertEquals("My Agent", created.path("name").asText());

        // GET by id
        assertEquals(200, get("/agents/" + id).statusCode());

        // PUT update
        HttpResponse<String> updated =
                put(
                        "/agents/" + id,
                        "{\"name\":\"Updated Agent\",\"roleDescription\":\"Updated role\"}");
        assertEquals(200, updated.statusCode());
        assertEquals("Updated Agent", MAPPER.readTree(updated.body()).path("name").asText());

        // DELETE
        assertEquals(204, delete("/agents/" + id).statusCode());

        // 404 after delete
        assertEquals(404, get("/agents/" + id).statusCode());
    }

    @Test
    @Order(6)
    @DisplayName("GET /agents/{id} with unknown id returns 404")
    void agentNotFound() throws Exception {
        HttpResponse<String> res = get("/agents/does-not-exist");
        assertEquals(404, res.statusCode());
        assertEquals("not_found", MAPPER.readTree(res.body()).path("error").asText());
    }

    // ── 4. Session create + run (full execution loop) ──────────────────────────

    @Test
    @Order(8)
    @DisplayName("POST /sessions creates session with CREATED status")
    void sessionCreate() throws Exception {
        HttpResponse<String> res =
                post(
                        "/sessions",
                        "{\"workspaceId\":\"ws-research\",\"workflowDefinitionId\":\"wf-research-pipeline\"}");
        assertEquals(201, res.statusCode());
        JsonNode body = MAPPER.readTree(res.body());
        assertFalse(body.path("id").asText().isBlank());
        assertEquals("CREATED", body.path("status").asText());
    }

    @Test
    @Order(9)
    @DisplayName(
            "POST /sessions/{id}/run executes and produces COMPLETED session, execution row, and knowledge row")
    void sessionRun() throws Exception {
        // 1. Subscribe SSE before triggering run
        TestSSEClient sse = new TestSSEClient(20, port, TOKEN);
        sse.connect();
        assertTrue(sse.isConnected());
        Thread.sleep(200);

        // 2. Create session pointing at the fixture workflow
        HttpResponse<String> createRes =
                post(
                        "/sessions",
                        "{\"workspaceId\":\"ws-research\",\"workflowDefinitionId\":\"wf-research-pipeline\"}");
        assertEquals(201, createRes.statusCode());
        String sessionId = MAPPER.readTree(createRes.body()).path("id").asText();

        // 3. Run
        HttpResponse<String> runRes =
                post("/sessions/" + sessionId + "/run", "\"Research the latest AI trends\"");
        assertEquals(202, runRes.statusCode());

        // 4. Wait for SESSION_COMPLETED event (up to 10 s)
        List<String> events = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 10_000;
        boolean completed = false;
        while (System.currentTimeMillis() < deadline) {
            String msg = sse.waitForMessage(1);
            if (msg == null) continue;
            JsonNode node = MAPPER.readTree(msg);
            // The connect-time permission snapshot is not part of the run's event sequence.
            if ("AGENT_PERMISSIONS_SYNC".equals(node.path("eventType").asText())) continue;
            events.add(msg);
            if ("SESSION_COMPLETED".equals(node.path("eventType").asText())) {
                completed = true;
                break;
            }
        }
        sse.disconnect();

        assertTrue(completed, "SESSION_COMPLETED event must be received. Events seen: " + events);

        // 5. Collect event types seen
        List<String> eventTypes = new ArrayList<>();
        for (String e : events) {
            eventTypes.add(MAPPER.readTree(e).path("eventType").asText());
        }
        assertTrue(eventTypes.contains("SESSION_STARTED"), "SESSION_STARTED missing");
        assertTrue(eventTypes.contains("AGENT_TOKEN"), "AGENT_TOKEN missing");
        assertTrue(eventTypes.contains("AGENT_REPORT_WRITTEN"), "AGENT_REPORT_WRITTEN missing");
        assertTrue(eventTypes.contains("SESSION_COMPLETED"), "SESSION_COMPLETED missing");

        // Ordering: SESSION_STARTED first
        assertEquals(
                "SESSION_STARTED", eventTypes.get(0), "SESSION_STARTED must be the first event");

        // 6. Verify session status in DB
        Thread.sleep(200); // let async thread finish writing
        var session = sessionRepo.findById(sessionId);
        assertTrue(session.isPresent());
        assertEquals(
                SessionStatus.COMPLETED,
                session.get().getStatus(),
                "Session must be COMPLETED in DB");

        // 7. Verify at least one agent_execution row with COMPLETED status
        boolean hasCompletedExec =
                execRepo.findAll().stream()
                        .anyMatch(
                                e ->
                                        sessionId.equals(e.getSessionId())
                                                && com.loom.domain.AgentExecutionStatus.COMPLETED
                                                        == e.getStatus());
        assertTrue(hasCompletedExec, "An agent_execution row with COMPLETED status must exist");

        // 8. Verify workspace_knowledge row was created
        boolean hasKnowledge =
                knowledgeRepo.findAll().stream()
                        .anyMatch(
                                k ->
                                        "ws-research".equals(k.getWorkspaceId())
                                                && k.getContent() != null
                                                && !k.getContent().isBlank());
        assertTrue(
                hasKnowledge, "A workspace_knowledge row must exist for the session's workspace");
    }

    @Test
    @Order(10)
    @DisplayName("POST /sessions with missing workspaceId returns 400")
    void sessionCreateValidation() throws Exception {
        HttpResponse<String> res =
                post("/sessions", "{\"workflowDefinitionId\":\"wf-research-pipeline\"}");
        assertEquals(400, res.statusCode());
        assertEquals("workspaceId is required", MAPPER.readTree(res.body()).path("error").asText());
    }

    // ── workspace screens: list stats, knowledge, executions, rename, delete ───

    @Test
    @Order(11)
    @DisplayName("GET /workspaces carries workflowCount, sessionCount and lastActiveAt")
    void workspaceListStats() throws Exception {
        JsonNode ws = null;
        for (JsonNode w : MAPPER.readTree(get("/workspaces").body())) {
            if ("ws-research".equals(w.path("id").asText())) ws = w;
        }
        assertNotNull(ws);
        assertEquals(1, ws.path("workflowCount").asInt());
        assertTrue(ws.path("sessionCount").asInt() >= 1);
        assertTrue(ws.path("lastActiveAt").asLong() >= 1700000002000L);
    }

    @Test
    @Order(12)
    @DisplayName("GET /workspaces/{id}/knowledge returns entries with agent and session ids")
    void workspaceKnowledge() throws Exception {
        HttpResponse<String> res = get("/workspaces/ws-research/knowledge");
        assertEquals(200, res.statusCode());
        JsonNode entries = MAPPER.readTree(res.body());
        JsonNode first = null;
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                assertTrue(
                        entries.get(i - 1).path("createdAt").asLong()
                                >= entries.get(i).path("createdAt").asLong(),
                        "knowledge is newest first");
            }
            if ("AI Trends 2025".equals(entries.get(i).path("title").asText())) {
                first = entries.get(i);
            }
        }
        assertNotNull(first);
        assertEquals("agent-researcher", first.path("agentDefinitionId").asText());
        assertEquals("session-completed", first.path("sessionId").asText());
        assertEquals(404, get("/workspaces/nope/knowledge").statusCode());
    }

    @Test
    @Order(13)
    @DisplayName("GET /sessions/{id}/executions lists executions; sort=recent orders newest first")
    void sessionExecutionsAndSort() throws Exception {
        JsonNode execs = MAPPER.readTree(get("/sessions/session-completed/executions").body());
        assertEquals(1, execs.size());
        assertEquals("exec-research", execs.get(0).path("id").asText());
        assertEquals(404, get("/sessions/nope/executions").statusCode());

        JsonNode sessions =
                MAPPER.readTree(get("/sessions?workspaceId=ws-research&sort=recent").body());
        for (int i = 1; i < sessions.size(); i++) {
            assertTrue(
                    sessions.get(i - 1).path("startedAt").asLong()
                            >= sessions.get(i).path("startedAt").asLong());
        }
    }

    @Test
    @Order(14)
    @DisplayName("PUT /workspaces/{id} renames; DELETE removes the workspace with its sessions")
    void workspaceRenameAndDelete() throws Exception {
        String id =
                MAPPER.readTree(post("/workspaces", "{\"name\":\"Temp\"}").body())
                        .path("id")
                        .asText();
        post(
                "/sessions",
                "{\"workspaceId\":\""
                        + id
                        + "\",\"workflowDefinitionId\":\"wf-research-pipeline\"}");

        HttpResponse<String> renamed = put("/workspaces/" + id, "{\"name\":\"Renamed\"}");
        assertEquals(200, renamed.statusCode());
        assertEquals("Renamed", MAPPER.readTree(renamed.body()).path("name").asText());
        assertEquals(400, put("/workspaces/" + id, "{\"name\":\" \"}").statusCode());
        assertEquals(404, put("/workspaces/nope", "{\"name\":\"X\"}").statusCode());

        assertEquals(204, delete("/workspaces/" + id).statusCode());
        assertEquals(404, get("/workspaces/" + id).statusCode());
        assertEquals(0, MAPPER.readTree(get("/sessions?workspaceId=" + id).body()).size());
        assertEquals(404, delete("/workspaces/" + id).statusCode());
        assertEquals(404, put("/workspaces/" + id, "{\"name\":\"Resurrect\"}").statusCode());
        assertEquals(404, get("/workspaces/" + id).statusCode());
    }
}
