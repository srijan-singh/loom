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
package com.loom.storage;

import static com.loom.storage.TestFixtures.AGENT_ID;
import static com.loom.storage.TestFixtures.EXEC_ID;
import static com.loom.storage.TestFixtures.KNOWLEDGE_ID;
import static com.loom.storage.TestFixtures.SESSION_ID;
import static com.loom.storage.TestFixtures.WORKFLOW_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.loom.domain.Session;
import com.loom.domain.SessionMessage;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.AgentRepository;
import com.loom.storage.repository.SessionMessageRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkflowRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Rows that other rows reference can be deleted once they have history. */
class DeleteWithHistoryTest {

    private Path dbFile;
    private SessionRepository sessions;
    private AgentExecutionRepository executions;
    private AgentRepository agents;
    private WorkflowRepository workflows;
    private WorkspaceKnowledgeRepository knowledge;
    private SessionMessageRepository messages;

    @BeforeEach
    void setUp() throws Exception {
        dbFile = Files.createTempFile("loom-delete-", ".db");
        DatabaseManager db = new DatabaseManager(dbFile.toString());
        TestFixtures.load(db);
        sessions = new SessionRepository(db);
        executions = new AgentExecutionRepository(db);
        agents = new AgentRepository(db);
        workflows = new WorkflowRepository(db);
        knowledge = new WorkspaceKnowledgeRepository(db);
        messages = new SessionMessageRepository(db);
    }

    @AfterEach
    void tearDown() throws Exception {
        Files.deleteIfExists(dbFile);
    }

    @Test
    void deletingSessionRemovesItsExecutionsAndKeepsKnowledge() {
        sessions.delete(SESSION_ID);

        assertTrue(sessions.findById(SESSION_ID).isEmpty());
        assertTrue(executions.findById(EXEC_ID).isEmpty());
        assertNull(knowledge.findById(KNOWLEDGE_ID).orElseThrow().getSourceExecutionId());
    }

    @Test
    void supervisorLogIsKeptInOrderAndGoesWithItsSession() {
        for (String text : new String[] {"first", "second"}) {
            SessionMessage m = new SessionMessage();
            m.setSessionId(SESSION_ID);
            m.setSender("user");
            m.setRecipient("supervisor");
            m.setKind("note");
            m.setText(text);
            messages.save(m);
        }

        assertEquals(
                List.of("first", "second"),
                messages.findBySessionId(SESSION_ID).stream()
                        .map(SessionMessage::getText)
                        .toList());
        sessions.delete(SESSION_ID);
        assertTrue(messages.findBySessionId(SESSION_ID).isEmpty());
    }

    @Test
    void knowledgeRemembersWhichSessionWroteItAfterTheSessionIsDeleted() {
        sessions.rename(SESSION_ID, "Baseline");

        sessions.delete(SESSION_ID);

        assertEquals(
                "Baseline", knowledge.findById(KNOWLEDGE_ID).orElseThrow().getSourceSessionLabel());
    }

    @Test
    void anUnnamedSessionIsRememberedByItsNumber() {
        Session s = sessions.findById(SESSION_ID).orElseThrow();
        s.setNumber(7);
        sessions.save(s);

        assertEquals(1, sessions.countKnowledge(SESSION_ID));
        sessions.delete(SESSION_ID);

        assertEquals(
                "Session #7",
                knowledge.findById(KNOWLEDGE_ID).orElseThrow().getSourceSessionLabel());
    }

    @Test
    void deletingAgentKeepsExecutionsWithoutAgent() {
        agents.delete(AGENT_ID);

        assertTrue(agents.findById(AGENT_ID).isEmpty());
        assertNull(executions.findById(EXEC_ID).orElseThrow().getAgentDefinitionId());
    }

    @Test
    void deletingWorkflowKeepsSessionsWithoutWorkflow() {
        workflows.delete(WORKFLOW_ID);

        assertTrue(workflows.findById(WORKFLOW_ID).isEmpty());
        assertNull(sessions.findById(SESSION_ID).orElseThrow().getWorkflowDefinitionId());
    }

    @Test
    void savingAfterTheReferencedRowWasDeletedStoresNoReference() {
        var execution = executions.findById(EXEC_ID).orElseThrow();
        var session = sessions.findById(SESSION_ID).orElseThrow();
        agents.delete(AGENT_ID);
        workflows.delete(WORKFLOW_ID);

        // an engine thread still holding the objects it loaded earlier
        executions.save(execution);
        sessions.save(session);

        assertNull(executions.findById(EXEC_ID).orElseThrow().getAgentDefinitionId());
        assertNull(sessions.findById(SESSION_ID).orElseThrow().getWorkflowDefinitionId());
    }

    @Test
    void deletesLeaveUnrelatedRowsReferencesAlone() {
        var otherAgent = agents.findById(AGENT_ID).orElseThrow();
        otherAgent.setId("agent-other");
        agents.save(otherAgent);
        var otherWorkflow = workflows.findById(WORKFLOW_ID).orElseThrow();
        otherWorkflow.setId("wf-other");
        workflows.save(otherWorkflow);
        var otherSession = sessions.findById(SESSION_ID).orElseThrow();
        otherSession.setId("session-other");
        otherSession.setWorkflowDefinitionId("wf-other");
        sessions.save(otherSession);
        var otherExec = executions.findById(EXEC_ID).orElseThrow();
        otherExec.setId("exec-other");
        otherExec.setSessionId("session-other");
        otherExec.setAgentDefinitionId("agent-other");
        executions.save(otherExec);

        agents.delete(AGENT_ID);
        workflows.delete(WORKFLOW_ID);
        sessions.delete(SESSION_ID);

        assertEquals(
                "agent-other",
                executions.findById("exec-other").orElseThrow().getAgentDefinitionId());
        assertEquals(
                "wf-other",
                sessions.findById("session-other").orElseThrow().getWorkflowDefinitionId());
    }

    @Test
    void sessionsAreListedByExecutionAndWorkspace() {
        assertEquals(1, executions.findBySessionId(SESSION_ID).size());
        assertEquals(0, executions.findBySessionId("nope").size());
    }
}
