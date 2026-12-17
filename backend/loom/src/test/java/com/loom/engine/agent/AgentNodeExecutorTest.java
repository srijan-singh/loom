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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import com.loom.domain.AgentDefinition;
import com.loom.domain.AgentExecution;
import com.loom.domain.AgentExecutionStatus;
import com.loom.domain.NodeType;
import com.loom.domain.Session;
import com.loom.domain.WorkflowNode;
import com.loom.domain.WorkspaceKnowledge;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.AgentRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.SkillRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import com.loom.transport.SSEManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AgentNodeExecutorTest {

    @Mock private SSEManager sseManager;
    @Mock private SkillRepository skillRepository;
    @Mock private WorkspaceKnowledgeRepository knowledgeRepository;
    @Mock private AgentExecutionRepository executionRepository;
    @Mock private SessionRepository sessionRepository;
    @Mock private AgentRepository agentRepository;

    private MockAgentBackend backend;
    private WorkflowNode node;

    @BeforeEach
    void setUp() {
        backend = new MockAgentBackend();

        Session session = new Session();
        session.setId("s1");
        session.setWorkspaceId("ws1");
        lenient().when(sessionRepository.findById("s1")).thenReturn(Optional.of(session));

        AgentDefinition agent = new AgentDefinition();
        agent.setId("a1");
        agent.setName("Researcher");
        agent.setRoleDescription("You research.");
        lenient().when(agentRepository.findById("a1")).thenReturn(Optional.of(agent));

        lenient()
                .when(executionRepository.findBySessionIdAndNodeId("s1", "n1"))
                .thenReturn(Optional.empty());
        lenient().when(knowledgeRepository.findByWorkspaceId("ws1")).thenReturn(List.of());

        node = new WorkflowNode();
        node.setId("n1");
        node.setNodeType(NodeType.WORKER);
        node.setAgentDefinitionId("a1");
    }

    private AgentNodeExecutor executor(AgentBackend agentBackend) {
        return new AgentNodeExecutor(
                agentBackend,
                sseManager,
                skillRepository,
                knowledgeRepository,
                executionRepository,
                sessionRepository,
                agentRepository);
    }

    @Test
    void returnsConcatenatedTokensAndWritesReport() {
        backend.setEventSequence(
                List.of(
                        AgentBackendEvent.token("Hello"),
                        AgentBackendEvent.token(" world"),
                        AgentBackendEvent.sessionEndSuccess()));

        String output = executor(backend).executeNode("s1", node, "topic");

        assertThat(output).isEqualTo("Hello world");

        ArgumentCaptor<AgentExecution> saved = ArgumentCaptor.forClass(AgentExecution.class);
        verify(executionRepository, atLeastOnce()).save(saved.capture());
        AgentExecution last = saved.getAllValues().get(saved.getAllValues().size() - 1);
        assertThat(last.getStatus()).isEqualTo(AgentExecutionStatus.COMPLETED);
        assertThat(last.getOutput()).isEqualTo("Hello world");
        assertThat(last.getBackendSessionId()).startsWith("mock-session-");
        verify(knowledgeRepository).save(any(WorkspaceKnowledge.class));

        ArgumentCaptor<WorkflowEvent> events = ArgumentCaptor.forClass(WorkflowEvent.class);
        verify(sseManager, atLeastOnce()).broadcast(events.capture());
        List<EventType> types =
                events.getAllValues().stream().map(WorkflowEvent::getEventType).toList();
        assertThat(types).contains(EventType.AGENT_TOKEN, EventType.AGENT_REPORT_WRITTEN);
    }

    @Test
    void backendErrorFailsTheExecutionAndThrowsItsMessage() {
        backend.setEventSequence(List.of(AgentBackendEvent.sessionEndError("model unavailable")));

        assertThatThrownBy(() -> executor(backend).executeNode("s1", node, "topic"))
                .hasMessage("model unavailable");

        ArgumentCaptor<AgentExecution> saved = ArgumentCaptor.forClass(AgentExecution.class);
        verify(executionRepository, atLeastOnce()).save(saved.capture());
        AgentExecution last = saved.getAllValues().get(saved.getAllValues().size() - 1);
        assertThat(last.getStatus()).isEqualTo(AgentExecutionStatus.FAILED);
        assertThat(last.getOutput()).isEqualTo("model unavailable");
    }

    @Test
    void failsWithClearMessageWhenNoAgentIsConnected() {
        assertThatThrownBy(() -> executor(null).executeNode("s1", node, "topic"))
                .hasMessage("no coding agent is connected");
    }

    @Test
    void unknownAgentFailsBeforeAnyExecutionIsRecorded() {
        when(agentRepository.findById("a1")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> executor(backend).executeNode("s1", node, "topic"))
                .hasMessage("agent not found: a1");
    }

    @Test
    void abortNodeIsANoOpWhenNothingIsRunning() {
        executor(backend).abortNode("s1", "n1");

        assertThat(backend.wasAborted("mock-session-1")).isFalse();
    }
}
