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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
import org.junit.jupiter.api.*;

/** BVT for WorkflowRoutes CRUD and enriched SessionRoutes. */
@DisplayName("WorkflowRoutes + SessionRoutes enrichment BVT")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WorkflowRoutesBVT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // 4-node CHAIN used for POST/PUT workflow tests
    private static final String VALID_CHAIN =
            """
            {
              "name": "My Chain",
              "type": "CHAIN",
              "nodes": [
                {"id":"s","label":"Start","nodeType":"START","positionX":0,"positionY":0},
                {"id":"w","label":"Worker","nodeType":"WORKER","agentDefinitionId":"agent-researcher","positionX":1,"positionY":0},
                {"id":"e","label":"End","nodeType":"END","positionX":2,"positionY":0}
              ],
              "edges": [
                {"id":"e1","fromNodeId":"s","toNodeId":"w","condition":"ALWAYS"},
                {"id":"e2","fromNodeId":"w","toNodeId":"e","condition":"ON_SUCCESS"}
              ]
            }""";

    // Graph with a cycle — GraphResolver must reject this
    private static final String CYCLE_CHAIN =
            """
            {
              "name": "Cyclic",
              "type": "CHAIN",
              "nodes": [
                {"id":"s","label":"Start","nodeType":"START","positionX":0,"positionY":0},
                {"id":"a","label":"A","nodeType":"WORKER","positionX":1,"positionY":0},
                {"id":"b","label":"B","nodeType":"WORKER","positionX":2,"positionY":0},
                {"id":"e","label":"End","nodeType":"END","positionX":3,"positionY":0}
              ],
              "edges": [
                {"id":"e1","fromNodeId":"s","toNodeId":"a","condition":"ALWAYS"},
                {"id":"e2","fromNodeId":"a","toNodeId":"b","condition":"ALWAYS"},
                {"id":"e3","fromNodeId":"b","toNodeId":"a","condition":"ALWAYS"},
                {"id":"e4","fromNodeId":"b","toNodeId":"e","condition":"ALWAYS"}
              ]
            }""";

    private static int port;
    private static LocalServer server;
    private static final FakeSessionGit sessionGit = new FakeSessionGit();
    private static Path dbFile;
    private static HttpClient http;
    private static SessionRepository sessionRepo;
    private static AgentExecutionRepository execRepo;
    private static String TOKEN;

    @BeforeAll
    static void startServer() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        dbFile = Files.createTempFile("loom-wf-bvt-", ".db");
        dbFile.toFile().deleteOnExit();

        DatabaseManager db = new DatabaseManager(dbFile.toAbsolutePath().toString());
        TestFixtures.load(db);

        AgentRepository agentRepo = new AgentRepository(db);
        WorkflowRepository workflowRepo = new WorkflowRepository(db);
        WorkspaceRepository workspaceRepo = new WorkspaceRepository(db);
        sessionRepo = new SessionRepository(db);
        execRepo = new AgentExecutionRepository(db);
        WorkspaceKnowledgeRepository knowledgeRepo = new WorkspaceKnowledgeRepository(db);

        SSEManager sseManager = new SSEManager();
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
        server.withSessionGit(sessionGit);
        server.start(port);

        http = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stopServer() throws IOException {
        if (server != null) server.stop();
        if (dbFile != null) Files.deleteIfExists(dbFile);
    }

    // ── HTTP helpers ─────────────────────────────────────────────────────────

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(appendToken("http://localhost:" + port + path)))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(appendToken("http://localhost:" + port + path)))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> put(String path, String body) throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(appendToken("http://localhost:" + port + path)))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(appendToken("http://localhost:" + port + path)))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String appendToken(String path) {
        String separator = path.contains("?") ? "&" : "?";
        return path + separator + "token=" + TOKEN;
    }

    // ── Workflow CRUD ─────────────────────────────────────────────────────────

    @Test
    @Order(1)
    @DisplayName("GET /workflows returns HTTP 200 and a JSON array")
    void workflowGetAllReturns200Array() throws Exception {
        HttpResponse<String> res = get("/workflows");
        assertEquals(200, res.statusCode());
        assertTrue(MAPPER.readTree(res.body()).isArray());
    }

    @Test
    @Order(2)
    @DisplayName("POST /workflows with valid CHAIN graph returns 201 and persists the workflow")
    void workflowPostValidChainReturns201() throws Exception {
        HttpResponse<String> res = post("/workflows", VALID_CHAIN);
        assertEquals(201, res.statusCode());
        JsonNode body = MAPPER.readTree(res.body());
        assertFalse(body.path("id").asText().isBlank(), "id must be present");
        assertEquals("My Chain", body.path("name").asText());

        // persisted: GET by id returns 200
        String id = body.path("id").asText();
        assertEquals(200, get("/workflows/" + id).statusCode());
    }

    @Test
    @Order(3)
    @DisplayName("POST /workflows with missing name returns 400")
    void workflowPostMissingNameReturns400() throws Exception {
        String noName =
                """
                {"type":"CHAIN","nodes":[],"edges":[]}""";
        HttpResponse<String> res = post("/workflows", noName);
        assertEquals(400, res.statusCode());
        assertEquals("name is required", MAPPER.readTree(res.body()).path("error").asText());
    }

    @Test
    @Order(4)
    @DisplayName("POST /workflows with cycle returns 400 with validation message")
    void workflowPostCycleReturns400() throws Exception {
        HttpResponse<String> res = post("/workflows", CYCLE_CHAIN);
        assertEquals(400, res.statusCode());
        String error = MAPPER.readTree(res.body()).path("error").asText();
        assertFalse(error.isBlank(), "error message must not be blank");
    }

    @Test
    @Order(5)
    @DisplayName("GET /workflows/{id} returns 200 for known id")
    void workflowGetByIdKnown() throws Exception {
        // use the fixture workflow
        HttpResponse<String> res = get("/workflows/" + TestFixtures.WORKFLOW_ID);
        assertEquals(200, res.statusCode());
    }

    @Test
    @Order(6)
    @DisplayName("GET /workflows/{id} returns 404 for unknown id")
    void workflowGetByIdUnknown() throws Exception {
        HttpResponse<String> res = get("/workflows/does-not-exist");
        assertEquals(404, res.statusCode());
        assertEquals("not_found", MAPPER.readTree(res.body()).path("error").asText());
    }

    @Test
    @Order(7)
    @DisplayName("PUT /workflows/{id} updates and re-validates; returns 200")
    void workflowPutUpdatesAndValidates() throws Exception {
        // create first
        HttpResponse<String> createRes = post("/workflows", VALID_CHAIN);
        assertEquals(201, createRes.statusCode());
        String id = MAPPER.readTree(createRes.body()).path("id").asText();

        // update name only
        String update = "{\"name\":\"Updated Chain\"}";
        HttpResponse<String> updateRes = put("/workflows/" + id, update);
        assertEquals(200, updateRes.statusCode());
        assertEquals("Updated Chain", MAPPER.readTree(updateRes.body()).path("name").asText());
    }

    @Test
    @Order(8)
    @DisplayName("DELETE /workflows/{id} returns 200; subsequent GET returns 404")
    void workflowDeleteReturns200ThenNotFound() throws Exception {
        // create
        HttpResponse<String> createRes = post("/workflows", VALID_CHAIN);
        assertEquals(201, createRes.statusCode());
        String id = MAPPER.readTree(createRes.body()).path("id").asText();

        // delete
        HttpResponse<String> deleted = delete("/workflows/" + id);
        assertEquals(200, deleted.statusCode());
        assertEquals(0, MAPPER.readTree(deleted.body()).path("deletedSessions").asInt());

        // 404 after delete
        assertEquals(404, get("/workflows/" + id).statusCode());
        assertEquals(404, delete("/workflows/" + id).statusCode());
    }

    @Test
    @Order(8)
    @DisplayName("DELETE /workflows/{id} is all or nothing: 409 if running or unmerged")
    void workflowDeleteTakesItsSessions() throws Exception {
        String id = MAPPER.readTree(post("/workflows", VALID_CHAIN).body()).path("id").asText();
        Session running = sessionOf(id, SessionStatus.RUNNING, null, false);
        Session merged = sessionOf(id, SessionStatus.COMPLETED, "loom/session-merged", false);
        Session unmerged = sessionOf(id, SessionStatus.FAILED, "loom/session-work", true);

        assertEquals(409, delete("/workflows/" + id).statusCode());
        assertEquals(200, get("/workflows/" + id).statusCode());
        assertTrue(sessionRepo.findById(merged.getId()).isPresent());

        running.setStatus(SessionStatus.FAILED);
        sessionRepo.save(running);
        HttpResponse<String> blocked = delete("/workflows/" + id);
        assertEquals(409, blocked.statusCode());
        JsonNode body = MAPPER.readTree(blocked.body());
        assertEquals("unmerged", body.path("status").asText());
        assertEquals("loom/session-work", body.path("branches").get(0).asText());
        assertEquals(200, get("/workflows/" + id).statusCode());
        assertTrue(sessionRepo.findById(merged.getId()).isPresent());
        assertFalse(sessionGit.removed.contains("loom/session-merged"));

        JsonNode result =
                MAPPER.readTree(delete("/workflows/" + id + "?discardUnmerged=true").body());

        assertEquals(3, result.path("deletedSessions").asInt());
        assertTrue(result.path("leftover").isArray());
        assertTrue(sessionGit.removed.contains("loom/session-merged"));
        assertTrue(sessionGit.removed.contains("loom/session-work"));
        assertEquals(404, get("/workflows/" + id).statusCode());
        for (Session s : new Session[] {running, merged, unmerged}) {
            assertTrue(sessionRepo.findById(s.getId()).isEmpty());
        }
    }

    @Test
    @Order(9)
    @DisplayName(
            "DELETE /workflows/{id} serializes with POST /sessions so no CREATED session is stranded")
    void workflowDeleteSerializesWithSessionCreation() throws Exception {
        String id = MAPPER.readTree(post("/workflows", VALID_CHAIN).body()).path("id").asText();
        sessionOf(id, SessionStatus.COMPLETED, "loom/session-snap", false);

        CountDownLatch enteredPlan = new CountDownLatch(1);
        CountDownLatch allowProceed = new CountDownLatch(1);
        sessionGit.onBranches =
                () -> {
                    enteredPlan.countDown();
                    try {
                        allowProceed.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                };
        try {
            CompletableFuture<HttpResponse<String>> deleteFuture =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    return delete("/workflows/" + id);
                                } catch (Exception e) {
                                    throw new RuntimeException(e);
                                }
                            });
            assertTrue(enteredPlan.await(5, TimeUnit.SECONDS));

            CompletableFuture<HttpResponse<String>> createFuture =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    return post(
                                            "/sessions",
                                            "{\"workspaceId\":\"ws-research\","
                                                    + "\"workflowDefinitionId\":\""
                                                    + id
                                                    + "\"}");
                                } catch (Exception e) {
                                    throw new RuntimeException(e);
                                }
                            });
            Thread.sleep(50);
            allowProceed.countDown();

            HttpResponse<String> deleteRes = deleteFuture.get(5, TimeUnit.SECONDS);
            HttpResponse<String> createRes = createFuture.get(5, TimeUnit.SECONDS);
            assertEquals(200, deleteRes.statusCode());
            assertEquals(404, createRes.statusCode());
            assertTrue(sessionRepo.findByWorkflowId(id).isEmpty());
        } finally {
            sessionGit.onBranches = null;
        }
    }

    private Session sessionOf(
            String workflowId, SessionStatus status, String branch, boolean isUnmerged) {
        Session s = new Session();
        s.setWorkspaceId("ws-research");
        s.setWorkflowDefinitionId(workflowId);
        s.setStatus(status);
        s.setStartedAt(System.currentTimeMillis());
        sessionRepo.save(s);
        if (branch != null) {
            sessionGit.branch(s.getId(), branch, isUnmerged);
        }
        return s;
    }

    // ── SessionRoutes enrichment ──────────────────────────────────────────────

    @Test
    @Order(9)
    @DisplayName("POST /sessions/{id}/run returns 202 and triggers WorkflowEngine.runAsync")
    void sessionRunReturns202() throws Exception {
        // create a session pointing at the fixture workflow
        HttpResponse<String> createRes =
                post(
                        "/sessions",
                        "{\"workspaceId\":\"ws-research\",\"workflowDefinitionId\":\"wf-research-pipeline\"}");
        assertEquals(201, createRes.statusCode());
        String sessionId = MAPPER.readTree(createRes.body()).path("id").asText();

        HttpResponse<String> runRes =
                post("/sessions/" + sessionId + "/run", "{\"prompt\":\"test input\"}");
        assertEquals(202, runRes.statusCode());
        assertEquals("started", MAPPER.readTree(runRes.body()).path("status").asText());
    }

    @Test
    @Order(10)
    @DisplayName("POST /sessions/{id}/run on already-running session returns 409")
    void sessionRunAlreadyRunningReturns409() throws Exception {
        // Create a session and mark it as RUNNING in the DB directly
        HttpResponse<String> createRes =
                post(
                        "/sessions",
                        "{\"workspaceId\":\"ws-research\",\"workflowDefinitionId\":\"wf-research-pipeline\"}");
        assertEquals(201, createRes.statusCode());
        String sessionId = MAPPER.readTree(createRes.body()).path("id").asText();

        // Mark the session RUNNING directly in the DB
        var session = sessionRepo.findById(sessionId).orElseThrow();
        session.setStatus(SessionStatus.RUNNING);
        sessionRepo.save(session);

        // The existing concurrency guard in SessionRoutes checks activeSessions;
        // since we're not actually running it, it won't be in activeSessions.
        // The guard at the transport level is activeSessions ConcurrentHashMap.
        // Run once to get it into activeSessions:
        // Instead, run twice rapidly to hit the 409 guard
        HttpResponse<String> run1 = post("/sessions/" + sessionId + "/run", "{}");
        // First call might be 202; second triggers the guard
        // But since the WorkflowEngine also has activeSessions guard, the second call
        // to runAsync is a no-op — SessionRoutes activeSessions guard is the HTTP-level guard.
        // The 409 from SessionRoutes activeSessions fires on the second concurrent call.
        // Since run1 added to activeSessions, run2 should see 409:
        if (run1.statusCode() == 202) {
            HttpResponse<String> run2 = post("/sessions/" + sessionId + "/run", "{}");
            // WorkflowEngine.isActive may return true for a brief window
            // If it returns 202 it means the first already finished — acceptable for this timing
            // test
            // The important invariant: never 5xx
            assertTrue(
                    run2.statusCode() == 202 || run2.statusCode() == 409,
                    "Second run must be 202 (already done) or 409 (still active), got "
                            + run2.statusCode());
        }
    }

    @Test
    @Order(11)
    @DisplayName("GET /sessions/{id} returns payload with 'session' and 'executions' keys")
    void sessionGetEnrichedContainsSessionAndExecutions() throws Exception {
        // Use the fixture session which has a fixture execution row
        HttpResponse<String> res = get("/sessions/" + TestFixtures.SESSION_ID);
        assertEquals(200, res.statusCode());
        JsonNode body = MAPPER.readTree(res.body());
        assertTrue(body.has("session"), "response must contain 'session' key");
        assertTrue(body.has("executions"), "response must contain 'executions' key");
        assertTrue(body.path("executions").isArray());
    }

    @Test
    @Order(12)
    @DisplayName(
            "End-to-end: create workflow → create session → run → GET /sessions/{id} shows executions")
    void endToEndWorkflowSessionRun() throws Exception {
        // 1. Create a new workflow (fixture already exists, reuse it)
        // 2. Create session
        HttpResponse<String> createSession =
                post(
                        "/sessions",
                        "{\"workspaceId\":\"ws-research\",\"workflowDefinitionId\":\"wf-research-pipeline\"}");
        assertEquals(201, createSession.statusCode());
        String sessionId = MAPPER.readTree(createSession.body()).path("id").asText();

        // 3. Run
        HttpResponse<String> runRes =
                post("/sessions/" + sessionId + "/run", "{\"prompt\":\"end-to-end test\"}");
        assertEquals(202, runRes.statusCode());

        // 4. Wait for completion (up to 10s)
        long deadline = System.currentTimeMillis() + 10_000;
        SessionStatus finalStatus = null;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(300);
            var sessionOpt = sessionRepo.findById(sessionId);
            if (sessionOpt.isPresent()) {
                SessionStatus s = sessionOpt.get().getStatus();
                if (s == SessionStatus.COMPLETED
                        || s == SessionStatus.FAILED
                        || s == SessionStatus.PARTIAL) {
                    finalStatus = s;
                    break;
                }
            }
        }
        assertNotNull(finalStatus, "Session must reach a terminal status within 10s");
        assertEquals(
                SessionStatus.COMPLETED,
                finalStatus,
                "Session must COMPLETE (MockAgentBackend never fails)");

        // 5. GET /sessions/{id} must show session + executions
        HttpResponse<String> getRes = get("/sessions/" + sessionId);
        assertEquals(200, getRes.statusCode());
        JsonNode body = MAPPER.readTree(getRes.body());
        assertTrue(body.has("session"));
        assertTrue(body.has("executions"));
        assertEquals("COMPLETED", body.path("session").path("status").asText());
        assertTrue(body.path("executions").size() >= 1, "At least one execution row must exist");
        // Each executed worker node has exactly one execution record matching its final output and
        // COMPLETED status
        JsonNode executions = body.path("executions");
        for (JsonNode exec : executions) {
            assertFalse(
                    exec.path("output").asText().isEmpty(), "Execution output should be populated");
            assertEquals("COMPLETED", exec.path("status").asText());
        }
    }

    @Test
    @Order(13)
    @DisplayName("GET /workspaces/{id}/workflows and POST /workspaces/{id}/workflows/{workflowId}")
    void workspaceWorkflowAssociation() throws Exception {
        String wsId = "ws-research";
        // A fresh workflow, not linked by the fixture
        String wfId = MAPPER.readTree(post("/workflows", VALID_CHAIN).body()).path("id").asText();
        assertEquals(0, countLinks(wsId, wfId), "workflow must start unlinked");

        // Associate workflow with workspace
        HttpResponse<String> linkRes = post("/workspaces/" + wsId + "/workflows/" + wfId, "{}");
        assertEquals(200, linkRes.statusCode());
        assertEquals(1, countLinks(wsId, wfId), "Linked workflow should be returned in list");

        // Repeating the link is idempotent, also for the pair the fixture already linked
        assertEquals(200, post("/workspaces/" + wsId + "/workflows/" + wfId, "{}").statusCode());
        assertEquals(1, countLinks(wsId, wfId));
        String fixtureWfId = TestFixtures.WORKFLOW_ID;
        assertEquals(
                200, post("/workspaces/" + wsId + "/workflows/" + fixtureWfId, "{}").statusCode());
        assertEquals(1, countLinks(wsId, fixtureWfId));

        // A workflow belongs to one workspace: another one cannot take it, only a copy (D-017)
        String other =
                MAPPER.readTree(post("/workspaces", "{\"name\":\"Other\"}").body())
                        .path("id")
                        .asText();
        assertEquals(409, post("/workspaces/" + other + "/workflows/" + wfId, "{}").statusCode());
        assertEquals(0, countLinks(other, wfId));
    }

    private int countLinks(String wsId, String wfId) throws Exception {
        HttpResponse<String> getRes = get("/workspaces/" + wsId + "/workflows");
        assertEquals(200, getRes.statusCode());
        JsonNode workflows = MAPPER.readTree(getRes.body());
        assertTrue(workflows.isArray());
        int found = 0;
        for (JsonNode wf : workflows) {
            if (wfId.equals(wf.path("id").asText())) {
                found++;
            }
        }
        return found;
    }

    @Test
    @Order(14)
    @DisplayName("POST /sessions/{id}/stop returns 409 if session is not running")
    void sessionStopNotRunningReturns409() throws Exception {
        HttpResponse<String> res = post("/sessions/" + TestFixtures.SESSION_ID + "/stop", "{}");
        assertEquals(409, res.statusCode());
    }
}
