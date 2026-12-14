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

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import org.junit.jupiter.api.*;

@DisplayName("AcpAgentBackend BVT: real ACP subprocess over stdio")
class AcpAgentBackendBVT {

    private AcpAgentBackend backend;

    /** Launches {@link FakeAcpAgent} in a child JVM with the test classpath. */
    static AcpAgentBackend fakeAgent(String mode) {
        AgentParameters params =
                AgentParameters.builder("java")
                        .args(
                                "-cp",
                                System.getProperty("java.class.path"),
                                FakeAcpAgent.class.getName(),
                                mode)
                        .build();
        return new AcpAgentBackend(
                params, new PermissionStore(), Duration.ofSeconds(30), Duration.ofSeconds(5));
    }

    @AfterEach
    void close() {
        if (backend != null) {
            backend.close();
        }
    }

    private static AgentSessionRequest request(String skill) {
        return AgentSessionRequest.builder()
                .agentId("a1")
                .skillContent(skill)
                .allowedMcpIds(List.of())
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
        String session = backend.createSession(request(null));
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(session, "hello", events::add);

        assertEquals("ok: hello", tokens(events));
        assertEquals(
                AgentBackendEvent.Type.SESSION_END_SUCCESS,
                events.get(events.size() - 1).getType());
    }

    @Test
    @DisplayName("skill content is prepended to the first prompt only")
    void skillPrepended() throws Exception {
        backend = fakeAgent("echo");
        String session = backend.createSession(request("You are a reviewer."));
        List<AgentBackendEvent> first = new CopyOnWriteArrayList<>();
        backend.sendPrompt(session, "go", first::add);
        List<AgentBackendEvent> second = new CopyOnWriteArrayList<>();
        backend.sendPrompt(session, "again", second::add);

        assertEquals("ok: You are a reviewer.\n\ngo", tokens(first));
        assertEquals("ok: again", tokens(second));
    }

    @Test
    @DisplayName("permission request blocks until resolved; ALLOW and DENY reach the agent")
    void permissionFlow() throws Exception {
        for (PermissionDecision decision : PermissionDecision.values()) {
            backend = fakeAgent("ask-permission");
            String session = backend.createSession(request(null));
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
    @DisplayName("unlaunchable agent → AgentBackendException from createSession")
    void unlaunchable() {
        backend =
                new AcpAgentBackend(
                        AgentParameters.builder("/nonexistent/agent").build(),
                        new PermissionStore(),
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5));
        assertThrows(AgentBackendException.class, () -> backend.createSession(request(null)));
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
