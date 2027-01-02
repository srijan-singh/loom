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
import com.loom.domain.Session;
import com.loom.domain.SessionStatus;
import com.loom.engine.FakeSessionGit;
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
    private static final FakeSessionGit sessionGit = new FakeSessionGit();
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
        SessionMessageRepository messageRepo = new SessionMessageRepository(db);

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
                        knowledgeRepo,
                        messageRepo);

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
        server.withSessionGit(sessionGit);
        server.withMessageRepository(messageRepo);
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
                post(
                        "/agents",
                        "{\"name\":\"My Agent\",\"roleDescription\":\"A helpful agent\","
                                + "\"guardrails\":\"No deletes\",\"model\":\"m/x\","
                                + "\"suggestedTools\":[\"github\",\"review\"]}");
        assertEquals(201, create.statusCode());
        JsonNode created = MAPPER.readTree(create.body());
        String id = created.path("id").asText();
        assertFalse(id.isBlank());
        assertEquals("My Agent", created.path("name").asText());
        JsonNode fetched = MAPPER.readTree(get("/agents/" + id).body());
        assertEquals("No deletes", fetched.path("guardrails").asText());
        assertEquals("m/x", fetched.path("model").asText());
        assertEquals("review", fetched.path("suggestedTools").path(1).asText());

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
    @DisplayName(
            "Supervisor log: readable; notes and decisions are 409 without a running supervisor")
    void supervisorLogRoutes() throws Exception {
        assertEquals("[]", get("/sessions/session-completed/messages").body());
        assertEquals(404, get("/sessions/nope/messages").statusCode());
        assertEquals(400, post("/sessions/session-completed/messages", "{}").statusCode());
        assertEquals(
                409,
                post("/sessions/session-completed/messages", "{\"text\":\"hi\"}").statusCode());
        assertEquals(
                409,
                post("/sessions/session-completed/decision/approve", "{\"reviewId\":\"r\"}")
                        .statusCode());
        assertEquals(
                409,
                post(
                                "/sessions/session-completed/decision/override",
                                "{\"reviewId\":\"r\",\"done\":true}")
                        .statusCode());
        assertEquals(
                404, post("/sessions/nope/decision/approve", "{\"reviewId\":\"r\"}").statusCode());
    }

    @Test
    @Order(15)
    @DisplayName("PATCH /sessions/{id} names a session; a blank name clears it; unknown id is 404")
    void sessionRename() throws Exception {
        HttpRequest.Builder req =
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/sessions/session-completed"))
                        .header("Content-Type", "application/json")
                        .header("X-Loom-Token", TOKEN);
        HttpResponse<String> named =
                http.send(
                        req.method(
                                        "PATCH",
                                        HttpRequest.BodyPublishers.ofString(
                                                "{\"name\":\" Baseline \"}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, named.statusCode());
        assertEquals("Baseline", MAPPER.readTree(named.body()).path("name").asText());
        assertEquals(
                "Baseline",
                MAPPER.readTree(get("/sessions/session-completed").body())
                        .path("session")
                        .path("name")
                        .asText());

        HttpResponse<String> cleared =
                http.send(
                        req.method("PATCH", HttpRequest.BodyPublishers.ofString("{\"name\":\"\"}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertTrue(MAPPER.readTree(cleared.body()).path("name").isNull());

        HttpResponse<String> missing =
                http.send(
                        HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/sessions/nope"))
                                .header("Content-Type", "application/json")
                                .header("X-Loom-Token", TOKEN)
                                .method("PATCH", HttpRequest.BodyPublishers.ofString("{}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(404, missing.statusCode());
    }

    @Test
    @Order(99) // fixture sessions are old, so pruning removes them; run last
    @DisplayName("POST /sessions/prune deletes sessions older than the cutoff and keeps the rest")
    void sessionPrune() throws Exception {
        long day = 24L * 3600 * 1000;
        long now = System.currentTimeMillis();
        Session old = prunable(now - 20 * day, now - 15 * day);
        Session recent = prunable(now - 3 * day, null);

        assertEquals(400, post("/sessions/prune", "{\"olderThanDays\":0}").statusCode());
        pruned(30);
        assertTrue(sessionRepo.findById(old.getId()).isPresent());

        // old finished 15 days ago, so a 14-day cutoff removes it; recent started 3 days ago
        assertTrue(pruned(14) >= 1);
        assertTrue(sessionRepo.findById(old.getId()).isEmpty());
        assertTrue(sessionRepo.findById(recent.getId()).isPresent());
    }

    @Test
    @Order(99)
    @DisplayName("Prune deletes a merged session with its branch, and keeps one with unmerged work")
    void sessionPruneKeepsUnmergedSessions() throws Exception {
        long old = System.currentTimeMillis() - 40L * 24 * 3600 * 1000;
        Session merged = prunable(old, old);
        sessionGit.branch(merged.getId(), "loom/session-merged", false);
        Session unmerged = prunable(old, old);
        sessionGit.branch(unmerged.getId(), "loom/session-work", true);

        JsonNode result = MAPPER.readTree(post("/sessions/prune", "{\"olderThanDays\":14}").body());

        assertTrue(sessionRepo.findById(merged.getId()).isEmpty());
        assertTrue(sessionGit.removed.contains("loom/session-merged"));
        assertTrue(sessionRepo.findById(unmerged.getId()).isPresent());
        assertFalse(sessionGit.removed.contains("loom/session-work"));
        assertTrue(result.path("keptSessions").asInt() >= 1);
        assertTrue(result.path("keptKnowledge").isInt());
        assertTrue(result.path("leftover").isArray());
        delete("/sessions/" + unmerged.getId() + "?discardUnmerged=true");
    }

    @Test
    @Order(99)
    @DisplayName("DELETE /sessions/{id} is 409 unmerged until the work is discarded")
    void sessionDeleteNeedsDiscardForUnmergedWork() throws Exception {
        Session s = prunable(System.currentTimeMillis(), null);
        sessionGit.branch(s.getId(), "loom/session-lost", true);

        HttpResponse<String> blocked = delete("/sessions/" + s.getId());
        assertEquals(409, blocked.statusCode());
        JsonNode body = MAPPER.readTree(blocked.body());
        assertEquals("unmerged", body.path("status").asText());
        assertEquals("loom/session-lost", body.path("branches").get(0).asText());
        assertTrue(sessionRepo.findById(s.getId()).isPresent());

        HttpResponse<String> discarded = delete("/sessions/" + s.getId() + "?discardUnmerged=true");
        assertEquals(200, discarded.statusCode());
        assertTrue(MAPPER.readTree(discarded.body()).path("leftover").isArray());
        assertTrue(sessionRepo.findById(s.getId()).isEmpty());
        assertTrue(sessionGit.removed.contains("loom/session-lost"));
    }

    @Test
    @Order(99)
    @DisplayName("Prune keeps a RUNNING session, and takes it once a restart has failed it")
    void sessionPruneSkipsRunningUntilRestartFailsIt() throws Exception {
        long old = System.currentTimeMillis() - 40L * 24 * 3600 * 1000;
        Session s = prunable(old, null);
        s.setStatus(SessionStatus.RUNNING);
        sessionRepo.save(s);

        pruned(14);
        assertTrue(sessionRepo.findById(s.getId()).isPresent());

        // What StartupReconciler does to a session the last engine left RUNNING.
        s.setStatus(SessionStatus.FAILED);
        s.setCompletedAt(old);
        sessionRepo.save(s);
        pruned(14);
        assertTrue(sessionRepo.findById(s.getId()).isEmpty());
    }

    private Session prunable(long startedAt, Long completedAt) {
        Session s = new Session();
        s.setWorkspaceId("ws-research");
        s.setWorkflowDefinitionId("wf-research-pipeline");
        s.setStatus(SessionStatus.COMPLETED);
        s.setStartedAt(startedAt);
        s.setCompletedAt(completedAt);
        sessionRepo.save(s);
        return s;
    }

    private int pruned(int days) throws Exception {
        String body = post("/sessions/prune", "{\"olderThanDays\":" + days + "}").body();
        return MAPPER.readTree(body).path("deleted").asInt();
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

        HttpResponse<String> deleted = delete("/workspaces/" + id);
        assertEquals(200, deleted.statusCode());
        assertTrue(MAPPER.readTree(deleted.body()).path("leftover").isArray());
        assertEquals(404, get("/workspaces/" + id).statusCode());
        assertEquals(0, MAPPER.readTree(get("/sessions?workspaceId=" + id).body()).size());
        assertEquals(404, delete("/workspaces/" + id).statusCode());
        assertEquals(404, put("/workspaces/" + id, "{\"name\":\"Resurrect\"}").statusCode());
        assertEquals(404, get("/workspaces/" + id).statusCode());
    }

    @Test
    @Order(15)
    @DisplayName("DELETE /workspaces/{id} removes its workflows, and is 409 on unmerged work")
    void workspaceDeleteTakesItsWorkflowsAndGuardsUnmergedWork() throws Exception {
        String ws =
                MAPPER.readTree(post("/workspaces", "{\"name\":\"Temp2\"}").body())
                        .path("id")
                        .asText();
        String wf =
                MAPPER.readTree(
                                post(
                                                "/workflows",
                                                "{\"name\":\"W\",\"type\":\"CHAIN\","
                                                        + "\"nodes\":[{\"id\":\"s\",\"label\":\"S\","
                                                        + "\"nodeType\":\"START\"},{\"id\":\"w\","
                                                        + "\"label\":\"W\",\"nodeType\":\"WORKER\","
                                                        + "\"agentDefinitionId\":\"agent-researcher\"},"
                                                        + "{\"id\":\"e\",\"label\":\"E\","
                                                        + "\"nodeType\":\"END\"}],"
                                                        + "\"edges\":[{\"id\":\"e1\",\"fromNodeId\":\"s\","
                                                        + "\"toNodeId\":\"w\",\"condition\":\"ALWAYS\"},"
                                                        + "{\"id\":\"e2\",\"fromNodeId\":\"w\","
                                                        + "\"toNodeId\":\"e\",\"condition\":\"ON_SUCCESS\"}]}")
                                        .body())
                        .path("id")
                        .asText();
        assertEquals(200, post("/workspaces/" + ws + "/workflows/" + wf, "{}").statusCode());
        String sessionId =
                MAPPER.readTree(
                                post(
                                                "/sessions",
                                                "{\"workspaceId\":\""
                                                        + ws
                                                        + "\",\"workflowDefinitionId\":\""
                                                        + wf
                                                        + "\"}")
                                        .body())
                        .path("id")
                        .asText();
        sessionGit.branch(sessionId, "loom/session-ws-work", true);

        HttpResponse<String> blocked = delete("/workspaces/" + ws);
        assertEquals(409, blocked.statusCode());
        assertEquals("unmerged", MAPPER.readTree(blocked.body()).path("status").asText());
        assertEquals(200, get("/workspaces/" + ws).statusCode());
        assertTrue(sessionRepo.findById(sessionId).isPresent());

        HttpResponse<String> discarded = delete("/workspaces/" + ws + "?discardUnmerged=true");
        assertEquals(200, discarded.statusCode());
        assertTrue(MAPPER.readTree(discarded.body()).path("leftover").isArray());
        assertEquals(404, get("/workspaces/" + ws).statusCode());
        assertEquals(404, get("/workflows/" + wf).statusCode());
        assertTrue(sessionRepo.findById(sessionId).isEmpty());
    }
}
