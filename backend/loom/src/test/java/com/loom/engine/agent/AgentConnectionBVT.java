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
import java.util.Map;

import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import org.junit.jupiter.api.*;

@DisplayName("AgentConnection BVT: initialization against a real ACP subprocess")
class AgentConnectionBVT {

    private static final Duration LONG = Duration.ofSeconds(30);

    private AgentConnection connection;

    @AfterEach
    void close() {
        if (connection != null) {
            connection.close();
        }
    }

    private static Map<String, Object> run(AgentConnection connection, boolean verify) {
        connection.connect(verify);
        return connection.status();
    }

    @Test
    @DisplayName("handshake only → connected with the agent's identity")
    void handshake() {
        connection = AgentConnection.of(AcpAgentBackendBVT.fakeAgent("echo"));
        assertEquals("connecting", connection.status().get("state"));

        Map<String, Object> status = run(connection, false);

        assertEquals("connected", status.get("state"));
        assertNotNull(status.get("version"));
    }

    @Test
    @DisplayName("verify prompt answered → connected")
    void verifyOk() {
        connection = AgentConnection.of(AcpAgentBackendBVT.fakeAgent("echo"));
        assertEquals("connected", run(connection, true).get("state"));
    }

    @Test
    @DisplayName(
            "verify prompt: tool permission is denied automatically and the agent still answers")
    void verifyDeniesPermission() {
        // "deny-required" fails its turn if the permission is ever approved.
        connection = AgentConnection.of(AcpAgentBackendBVT.fakeAgent("deny-required", LONG));
        assertEquals("connected", run(connection, true).get("state"));
    }

    @Test
    @DisplayName("verify prompt with no text → failed, 'empty answer'")
    void verifyEmpty() {
        connection = AgentConnection.of(AcpAgentBackendBVT.fakeAgent("silent"));
        Map<String, Object> status = run(connection, true);
        assertEquals("failed", status.get("state"));
        assertTrue(status.get("error").toString().contains("empty"), status.toString());
    }

    @Test
    @DisplayName("verify prompt answered with whitespace only → failed, 'empty answer'")
    void verifyBlank() {
        connection = AgentConnection.of(AcpAgentBackendBVT.fakeAgent("blank"));
        Map<String, Object> status = run(connection, true);
        assertEquals("failed", status.get("state"));
        assertTrue(status.get("error").toString().contains("empty"), status.toString());
    }

    @Test
    @DisplayName("a failed startup closes the backend so no agent process is left behind")
    void failedStartupClosesBackend() {
        connection = AgentConnection.of(AcpAgentBackendBVT.fakeAgent("silent"));
        assertEquals("failed", run(connection, true).get("state"));
        assertThrows(
                AgentBackendException.class,
                () ->
                        connection
                                .backend()
                                .createSession(
                                        AgentSessionRequest.builder()
                                                .agentId("a")
                                                .allowedMcpIds(List.of())
                                                .build()));
    }

    @Test
    @DisplayName("close during startup is final: the connection never reports connected")
    void closedConnectionStaysClosed() {
        connection = AgentConnection.of(AcpAgentBackendBVT.fakeAgent("echo"));
        connection.close();
        Map<String, Object> status = run(connection, true);
        assertEquals("failed", status.get("state"));
    }

    @Test
    @DisplayName("agent process dying after connect → health reports failed, not connected")
    void agentDiesAfterConnect() throws Exception {
        connection = AgentConnection.of(AcpAgentBackendBVT.fakeAgent("exit-on-prompt"));
        assertEquals("connected", run(connection, false).get("state"));

        String session =
                connection
                        .backend()
                        .createSession(
                                AgentSessionRequest.builder()
                                        .agentId("a")
                                        .allowedMcpIds(List.of())
                                        .build());
        connection.backend().sendPrompt(session, "go", event -> {});

        long deadline = System.currentTimeMillis() + 15_000;
        while ("connected".equals(connection.status().get("state"))
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        Map<String, Object> status = connection.status();
        assertEquals("failed", status.get("state"));
        assertNull(status.get("version"));
        assertFalse(status.get("error").toString().isBlank());
    }

    @Test
    @DisplayName("agent that cannot be launched → failed with error")
    void unlaunchable() {
        connection =
                AgentConnection.of(
                        new AcpAgentBackend(
                                AgentParameters.builder("/nonexistent/agent").build(),
                                new PermissionStore(),
                                Duration.ofSeconds(5),
                                Duration.ofSeconds(5)));
        Map<String, Object> status = run(connection, false);
        assertEquals("failed", status.get("state"));
        assertFalse(status.get("error").toString().isBlank());
    }

    @Test
    @DisplayName("agent type that needs a path but has none → failed immediately")
    void missingPath() {
        connection = AgentConnection.create("other", " ");
        assertEquals("failed", connection.status().get("state"));
        assertNull(connection.backend());
        assertDoesNotThrow(() -> connection.start(false));
    }

    @Test
    @DisplayName("start() connects in the background")
    void backgroundStart() throws Exception {
        connection = AgentConnection.of(AcpAgentBackendBVT.fakeAgent("echo"));
        connection.start(false);
        long deadline = System.currentTimeMillis() + 20_000;
        while ("connecting".equals(connection.status().get("state"))
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals("connected", connection.status().get("state"));
    }
}
