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

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("AcpAgentBackend BVT: real ACP subprocess over stdio")
class AcpAgentBackendBVT {

    private AcpAgentBackend backend;

    /** Launches {@link FakeAcpAgent} in a child JVM (the test JVM's own runtime). */
    static AcpAgentBackend fakeAgent(String mode) {
        return fakeAgent(mode, Duration.ofSeconds(5));
    }

    static AcpAgentBackend fakeAgent(String mode, Duration permissionTimeout) {
        boolean windows = System.getProperty("os.name", "").toLowerCase().startsWith("windows");
        String java =
                Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java")
                        .toString();
        AgentParameters params =
                AgentParameters.builder(java)
                        .args(
                                "-cp",
                                System.getProperty("java.class.path"),
                                FakeAcpAgent.class.getName(),
                                mode)
                        .build();
        return new AcpAgentBackend(
                params, new PermissionStore(), Duration.ofSeconds(30), permissionTimeout);
    }

    @AfterEach
    void close() {
        if (backend != null) {
            backend.close();
        }
    }

    private static AgentSessionRequest request() {
        return AgentSessionRequest.builder()
                .agentId("a1")
                .worktreePath(System.getProperty("java.io.tmpdir"))
                .build();
    }

    private static String tokens(List<AgentBackendEvent> events) {
        StringBuilder sb = new StringBuilder();
        events.stream()
                .filter(e -> e.getType() == AgentBackendEvent.Type.TOKEN)
                .forEach(e -> sb.append(e.getToken()));
        return sb.toString();
    }

    @Test
    @DisplayName("prompt streams the agent's text as TOKEN events and ends successfully")
    void streamsTokens() throws Exception {
        backend = fakeAgent("echo");
        String session = backend.createSession(request());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(session, "hello", events::add);

        assertEquals("ok: hello", tokens(events));
        assertEquals(
                AgentBackendEvent.Type.SESSION_END_SUCCESS,
                events.get(events.size() - 1).getType());
    }

    @Test
    @DisplayName("permission request blocks until resolved; ALLOW and DENY reach the agent")
    void permissionFlow() throws Exception {
        for (PermissionDecision decision : PermissionDecision.values()) {
            backend = fakeAgent("ask-permission");
            String session = backend.createSession(request());
            List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
            backend.sendPrompt(
                    session,
                    "go",
                    event -> {
                        events.add(event);
                        if (event.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST) {
                            backend.getPermissionStore().resolve(event.getRequestId(), decision);
                        }
                    });

            assertEquals(
                    decision == PermissionDecision.ALLOW ? "allowed" : "denied", tokens(events));
            assertTrue(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e.getType()
                                                    == AgentBackendEvent.Type.PERMISSION_RESOLVED));
            backend.close();
        }
    }

    @Test
    @DisplayName("DENY selects the agent's reject option; ALLOW selects the allow option")
    void permissionOutcome() throws Exception {
        for (PermissionDecision decision : PermissionDecision.values()) {
            backend = fakeAgent("permission-outcome");
            String session = backend.createSession(request());
            List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
            backend.sendPrompt(
                    session,
                    "go",
                    event -> {
                        events.add(event);
                        if (event.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST) {
                            backend.getPermissionStore().resolve(event.getRequestId(), decision);
                        }
                    });

            assertEquals(
                    decision == PermissionDecision.ALLOW ? "selected:allow" : "selected:reject",
                    tokens(events));
            backend.close();
        }
    }

    @Test
    @DisplayName("a request within the auto-approve level is allowed without asking")
    void autoApprovesWithinLevel() throws Exception {
        backend = fakeAgent("permission-outcome");
        String session =
                backend.createSession(
                        AgentSessionRequest.builder()
                                .worktreePath(System.getProperty("java.io.tmpdir"))
                                .autoApprove(ApprovalLevel.COMMANDS)
                                .build());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(session, "go", events::add);

        assertEquals("selected:allow", tokens(events));
        assertTrue(
                events.stream()
                        .noneMatch(e -> e.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST));
        // The decision is still recorded, with what was approved.
        AgentBackendEvent auto =
                events.stream()
                        .filter(e -> e.getType() == AgentBackendEvent.Type.PERMISSION_RESOLVED)
                        .findFirst()
                        .orElseThrow();
        assertEquals("auto", auto.getPermissionDecision());
        assertTrue(auto.getPermissionDescription().contains("[commands]"));
    }

    @Test
    @DisplayName(
            "a request that says 'other' is not auto-approved even if the tool call was announced")
    void otherKindWaitsForUserEvenIfToolAnnounced() throws Exception {
        backend = fakeAgent("permission-after-call");
        String session =
                backend.createSession(
                        AgentSessionRequest.builder()
                                .worktreePath(System.getProperty("java.io.tmpdir"))
                                .autoApprove(ApprovalLevel.COMMANDS)
                                .build());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(
                session,
                "go",
                event -> {
                    events.add(event);
                    if (event.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST) {
                        backend.getPermissionStore()
                                .resolve(event.getRequestId(), PermissionDecision.ALLOW);
                    }
                });

        assertEquals("selected:allow", tokens(events));
        assertTrue(
                events.stream()
                        .anyMatch(e -> e.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST));
    }

    /** Runs a write request for {@code path} under write auto-approval; true if it was asked. */
    private boolean writeIsAsked(String path, Path worktree) throws Exception {
        backend = fakeAgent("permission-write:" + path);
        String session =
                backend.createSession(
                        AgentSessionRequest.builder()
                                .worktreePath(worktree.toString())
                                .autoApprove(ApprovalLevel.WRITE)
                                .build());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(
                session,
                "go",
                event -> {
                    events.add(event);
                    if (event.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST) {
                        backend.getPermissionStore()
                                .resolve(event.getRequestId(), PermissionDecision.DENY);
                    }
                });
        boolean asked =
                events.stream()
                        .anyMatch(e -> e.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST);
        assertEquals(asked ? "selected:reject" : "selected:allow", tokens(events));
        backend.close();
        return asked;
    }

    @Test
    @DisplayName("a write inside the worktree is auto-approved; one outside it, or unknown, asks")
    void writesAreBoundedByWorktree(@TempDir Path worktree) throws Exception {
        assertFalse(writeIsAsked("src/a.txt", worktree));
        assertFalse(writeIsAsked(worktree.resolve("new/b.txt").toString(), worktree));

        assertTrue(writeIsAsked("/etc/passwd", worktree));
        assertTrue(writeIsAsked("../outside.txt", worktree));
        assertTrue(writeIsAsked("src/../../outside.txt", worktree));
        assertTrue(writeIsAsked("", worktree)); // names no location: not known to stay inside
        assertFalse(writeIsAsked("src/../x.txt", worktree));
    }

    @Test
    @DisplayName("a symlink in the worktree does not lead a write out of it")
    void writeThroughSymlinkAsks(@TempDir Path worktree, @TempDir Path elsewhere) throws Exception {
        Files.createSymbolicLink(worktree.resolve("link"), elsewhere);

        assertTrue(writeIsAsked("link/c.txt", worktree));
        // ".." applies to the symlink's target directory, not to the worktree
        assertTrue(writeIsAsked("link/../x.txt", worktree));
    }

    @Test
    @DisplayName("a dangling symlink pointing outside the worktree does not take a write out of it")
    void writeThroughDanglingSymlinkAsks(@TempDir Path worktree, @TempDir Path elsewhere)
            throws Exception {
        Files.createSymbolicLink(worktree.resolve("dangling"), elsewhere.resolve("missing.txt"));

        assertTrue(writeIsAsked("dangling", worktree));
    }

    @Test
    @DisplayName("a request beyond the auto-approve level still waits for the user")
    void asksBeyondLevel() throws Exception {
        backend = fakeAgent("permission-outcome");
        String session =
                backend.createSession(
                        AgentSessionRequest.builder()
                                .worktreePath(System.getProperty("java.io.tmpdir"))
                                .autoApprove(ApprovalLevel.WRITE) // the fake asks to run a command
                                .build());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(
                session,
                "go",
                event -> {
                    events.add(event);
                    if (event.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST) {
                        backend.getPermissionStore()
                                .resolve(event.getRequestId(), PermissionDecision.DENY);
                    }
                });

        assertEquals("selected:reject", tokens(events));
    }

    @Test
    @DisplayName("an unanswered permission request is reported as expired and dropped")
    void permissionExpires() throws Exception {
        backend = fakeAgent("ask-permission", Duration.ofMillis(500));
        String session = backend.createSession(request());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(session, "go", events::add);

        AgentBackendEvent requested =
                events.stream()
                        .filter(e -> e.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST)
                        .findFirst()
                        .orElseThrow();
        AgentBackendEvent ended =
                events.stream()
                        .filter(e -> e.getType() == AgentBackendEvent.Type.PERMISSION_RESOLVED)
                        .findFirst()
                        .orElseThrow();
        assertEquals(requested.getRequestId(), ended.getRequestId());
        assertEquals("expired", ended.getPermissionDecision());
        assertFalse(backend.getPermissionStore().hasPending(requested.getRequestId()));
    }

    @Test
    @DisplayName("aborting a session revokes its pending approval: a late Allow is not accepted")
    void abortRevokesPendingPermission() throws Exception {
        backend = fakeAgent("ask-permission");
        String session = backend.createSession(request());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        List<Boolean> lateAllow = new CopyOnWriteArrayList<>();
        backend.sendPrompt(
                session,
                "go",
                event -> {
                    events.add(event);
                    if (event.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST) {
                        backend.abort(session);
                        lateAllow.add(
                                backend.getPermissionStore()
                                        .resolve(event.getRequestId(), PermissionDecision.ALLOW));
                    }
                });

        assertEquals(List.of(false), lateAllow);
        AgentBackendEvent ended =
                events.stream()
                        .filter(e -> e.getType() == AgentBackendEvent.Type.PERMISSION_RESOLVED)
                        .findFirst()
                        .orElseThrow();
        assertEquals("cancelled", ended.getPermissionDecision());
    }

    @Test
    @DisplayName("aborting during auto-approval delivers cancellation rather than allow")
    void abortDuringAutoApproval() throws Exception {
        backend = fakeAgent("permission-outcome");
        String session =
                backend.createSession(
                        AgentSessionRequest.builder()
                                .worktreePath(System.getProperty("java.io.tmpdir"))
                                .autoApprove(ApprovalLevel.COMMANDS)
                                .build());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(
                session,
                "go",
                event -> {
                    events.add(event);
                    if (event.getType() == AgentBackendEvent.Type.PERMISSION_RESOLVED
                            && "auto".equals(event.getPermissionDecision())) {
                        backend.abort(session);
                    }
                });

        assertEquals("cancelled", tokens(events));
    }

    @Test
    @DisplayName("a subscriber failing on the permission event does not leave the request pending")
    void permissionRequestDeliveryFails() throws Exception {
        backend = fakeAgent("ask-permission");
        String session = backend.createSession(request());
        List<String> requestIds = new CopyOnWriteArrayList<>();
        backend.sendPrompt(
                session,
                "go",
                event -> {
                    if (event.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST) {
                        requestIds.add(event.getRequestId());
                        throw new IllegalStateException("subscriber is gone");
                    }
                });

        assertEquals(1, requestIds.size());
        assertFalse(backend.getPermissionStore().hasPending(requestIds.get(0)));
    }

    @Test
    @DisplayName("tool result keeps the tool's name and falls back to content text")
    void toolResultKeepsName() throws Exception {
        backend = fakeAgent("tool");
        String session = backend.createSession(request());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(session, "go", events::add);

        AgentBackendEvent call =
                events.stream()
                        .filter(e -> e.getType() == AgentBackendEvent.Type.TOOL_CALL)
                        .findFirst()
                        .orElseThrow();
        AgentBackendEvent result =
                events.stream()
                        .filter(e -> e.getType() == AgentBackendEvent.Type.TOOL_RESULT)
                        .findFirst()
                        .orElseThrow();
        assertEquals("bash", call.getToolName());
        assertEquals("bash", result.getToolName());
        assertEquals("a.txt", result.getToolResult());
    }

    @Test
    @DisplayName("close is terminal: a closed backend does not start a new agent")
    void closeIsTerminal() throws Exception {
        backend = fakeAgent("echo");
        backend.connect();
        backend.close();
        assertThrows(AgentBackendException.class, () -> backend.createSession(request()));
        assertThrows(AgentBackendException.class, backend::connect);
    }

    @Test
    @DisplayName("an agent that dies is reported to the termination listener; close is not")
    void terminationIsReported() throws Exception {
        backend = fakeAgent("exit-on-prompt");
        CountDownLatch died = new CountDownLatch(1);
        backend.onTerminated(reason -> died.countDown());
        String session = backend.createSession(request());
        backend.sendPrompt(session, "go", event -> {});
        assertTrue(died.await(15, TimeUnit.SECONDS), "listener not called after the agent died");

        AcpAgentBackend closedOnPurpose = fakeAgent("echo");
        CountDownLatch unexpected = new CountDownLatch(1);
        closedOnPurpose.onTerminated(reason -> unexpected.countDown());
        closedOnPurpose.connect();
        closedOnPurpose.close();
        assertFalse(unexpected.await(1, TimeUnit.SECONDS), "close() must not count as a crash");
    }

    @Test
    @DisplayName("unlaunchable agent → AgentBackendException from createSession")
    void unlaunchable() {
        backend =
                new AcpAgentBackend(
                        AgentParameters.builder("/nonexistent/agent").build(),
                        new PermissionStore(),
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5));
        assertThrows(AgentBackendException.class, () -> backend.createSession(request()));
    }

    @Test
    @DisplayName("abort is safe before the agent has started")
    void abortBeforeStart() {
        backend = fakeAgent("echo");
        assertDoesNotThrow(() -> backend.abort("nope"));
    }

    @Test
    @DisplayName("launch parameters per agent type")
    void launchParameters() {
        AgentParameters opencode = AcpAgentBackend.launchParameters("opencode", "/bin/opencode");
        assertEquals("/bin/opencode", opencode.getCommand());
        assertEquals(List.of("acp"), opencode.getArgs());

        assertEquals("npx", AcpAgentBackend.launchParameters("claude", null).getCommand());
        assertEquals("npx", AcpAgentBackend.launchParameters("codex", null).getCommand());
        assertEquals(
                "/x/agent", AcpAgentBackend.launchParameters("other", "/x/agent").getCommand());
        assertThrows(
                IllegalArgumentException.class,
                () -> AcpAgentBackend.launchParameters("other", " "));
    }
}
