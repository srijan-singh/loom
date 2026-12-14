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
package com.loom.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.loom.engine.agent.AgentBackendEvent;
import com.loom.engine.agent.AgentBackendException;
import com.loom.engine.agent.AgentEventSubscriber;
import com.loom.engine.agent.AgentSessionRequest;
import com.loom.engine.agent.MockAgentBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link MockAgentBackend} behaviour used for offline tests that exercise the {@link
 * com.loom.engine.agent.AgentBackend} port.
 */
class AgentBackendAdapterTest {

    private MockAgentBackend backend;

    @BeforeEach
    void setUp() {
        backend = new MockAgentBackend();
    }

    // ── createSession ─────────────────────────────────────────────────────────

    @Test
    void createSession_returnsDeterministicId() throws AgentBackendException {
        AgentSessionRequest req =
                AgentSessionRequest.builder()
                        .agentId("agent-1")
                        .skillContent("Be helpful.")
                        .allowedMcpIds(Collections.emptyList())
                        .worktreePath(null)
                        .build();

        String id1 = backend.createSession(req);
        String id2 = backend.createSession(req);

        assertThat(id1).startsWith("mock-session-");
        assertThat(id2).startsWith("mock-session-");
        assertThat(id1).isNotEqualTo(id2);
    }

    // ── sendPrompt default sequence ───────────────────────────────────────────

    @Test
    void sendPrompt_defaultSequence_emitsTokensThenSuccess() throws AgentBackendException {
        String sessionId = backend.createSession(sessionReq());

        List<AgentBackendEvent> received = new ArrayList<>();
        backend.sendPrompt(sessionId, "hello", received::add);

        assertThat(received).isNotEmpty();
        // Last event must be SESSION_END_SUCCESS
        assertThat(received.get(received.size() - 1).getType())
                .isEqualTo(AgentBackendEvent.Type.SESSION_END_SUCCESS);
        // All events before the terminal must be tokens
        received.subList(0, received.size() - 1)
                .forEach(e -> assertThat(e.getType()).isEqualTo(AgentBackendEvent.Type.TOKEN));
    }

    // ── abort ─────────────────────────────────────────────────────────────────

    @Test
    void abort_marksSessionCancelled_sendPromptEmitsError() throws AgentBackendException {
        String sessionId = backend.createSession(sessionReq());
        backend.abort(sessionId);

        assertThat(backend.wasAborted(sessionId)).isTrue();

        List<AgentBackendEvent> received = new ArrayList<>();
        backend.sendPrompt(sessionId, "prompt", received::add);

        assertThat(received).hasSize(1);
        assertThat(received.get(0).getType()).isEqualTo(AgentBackendEvent.Type.SESSION_END_ERROR);
    }

    // ── failOnSessionId ───────────────────────────────────────────────────────

    @Test
    void failOnSessionId_causesSendPromptToEmitError() throws AgentBackendException {
        String sessionId = backend.createSession(sessionReq());
        backend.failOnSessionId(sessionId);

        List<AgentBackendEvent> received = new ArrayList<>();
        backend.sendPrompt(sessionId, "prompt", received::add);

        assertThat(received).hasSize(1);
        assertThat(received.get(0).getType()).isEqualTo(AgentBackendEvent.Type.SESSION_END_ERROR);
        assertThat(received.get(0).getErrorMessage()).isNotBlank();
    }

    // ── setEventSequence ─────────────────────────────────────────────────────

    @Test
    void setEventSequence_customSequenceIsEmitted() throws AgentBackendException {
        List<AgentBackendEvent> custom =
                List.of(
                        AgentBackendEvent.token("custom-token"),
                        AgentBackendEvent.toolCall("my-tool", Collections.emptyMap()),
                        AgentBackendEvent.sessionEndSuccess());
        backend.setEventSequence(custom);

        String sessionId = backend.createSession(sessionReq());
        List<AgentBackendEvent> received = new ArrayList<>();
        backend.sendPrompt(sessionId, "go", received::add);

        assertThat(received).hasSize(3);
        assertThat(received.get(0).getType()).isEqualTo(AgentBackendEvent.Type.TOKEN);
        assertThat(received.get(0).getToken()).isEqualTo("custom-token");
        assertThat(received.get(1).getType()).isEqualTo(AgentBackendEvent.Type.TOOL_CALL);
        assertThat(received.get(1).getToolName()).isEqualTo("my-tool");
        assertThat(received.get(2).getType()).isEqualTo(AgentBackendEvent.Type.SESSION_END_SUCCESS);
    }

    // ── setEventSequence without terminal event ───────────────────────────────

    @Test
    void setEventSequence_withoutTerminal_appendsSuccess() throws AgentBackendException {
        backend.setEventSequence(List.of(AgentBackendEvent.token("tok")));

        String sessionId = backend.createSession(sessionReq());
        List<AgentBackendEvent> received = new ArrayList<>();
        backend.sendPrompt(sessionId, "go", received::add);

        assertThat(received).hasSize(2);
        assertThat(received.get(1).getType()).isEqualTo(AgentBackendEvent.Type.SESSION_END_SUCCESS);
    }

    // ── persistExecution ─────────────────────────────────────────────────────

    @Test
    void persistExecution_storesWorktreePath() throws AgentBackendException {
        String sessionId = backend.createSession(sessionReq());
        backend.persistExecution(sessionId, "/tmp/worktrees/exec-1-node-A");

        assertThat(backend.getPersistedWorktreePath(sessionId))
                .isEqualTo("/tmp/worktrees/exec-1-node-A");
    }

    @Test
    void persistExecution_withNullWorktreePath_stores() throws AgentBackendException {
        String sessionId = backend.createSession(sessionReq());
        backend.persistExecution(sessionId, null);

        assertThat(backend.getPersistedWorktreePath(sessionId)).isNull();
    }

    // ── permission events ─────────────────────────────────────────────────────

    @Test
    void sendPrompt_withPermissionRequestEvent_isDeliveredToSubscriber()
            throws AgentBackendException {
        backend.setEventSequence(
                List.of(
                        AgentBackendEvent.permissionRequest("req-1", "access filesystem"),
                        AgentBackendEvent.permissionResolved("req-1", "allow"),
                        AgentBackendEvent.sessionEndSuccess()));

        String sessionId = backend.createSession(sessionReq());
        List<AgentBackendEvent> received = new ArrayList<>();
        backend.sendPrompt(sessionId, "go", received::add);

        assertThat(received).hasSize(3);
        assertThat(received.get(0).getType()).isEqualTo(AgentBackendEvent.Type.PERMISSION_REQUEST);
        assertThat(received.get(0).getRequestId()).isEqualTo("req-1");
        assertThat(received.get(0).getPermissionDescription()).isEqualTo("access filesystem");
        assertThat(received.get(1).getType()).isEqualTo(AgentBackendEvent.Type.PERMISSION_RESOLVED);
        assertThat(received.get(1).getPermissionDecision()).isEqualTo("allow");
    }

    // ── AgentEventSubscriber functional interface ─────────────────────────────

    @Test
    void agentEventSubscriber_lambdaWorks() throws AgentBackendException {
        String sessionId = backend.createSession(sessionReq());
        List<AgentBackendEvent> collected = new ArrayList<>();

        AgentEventSubscriber subscriber = event -> collected.add(event);
        backend.sendPrompt(sessionId, "hi", subscriber);

        assertThat(collected).isNotEmpty();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private AgentSessionRequest sessionReq() {
        return AgentSessionRequest.builder()
                .agentId("agent-test")
                .skillContent(null)
                .allowedMcpIds(Collections.emptyList())
                .worktreePath(null)
                .build();
    }
}
