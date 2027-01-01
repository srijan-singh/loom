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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.loom.domain.AgentExecution;
import com.loom.domain.AgentExecutionStatus;
import com.loom.domain.Session;
import com.loom.domain.SessionStatus;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.SessionRepository;
import org.junit.jupiter.api.Test;

class StartupReconcilerTest {

    private final AgentExecutionRepository executions = mock(AgentExecutionRepository.class);
    private final SessionRepository sessions = mock(SessionRepository.class);

    /** Records calls instead of running git. */
    private static final class RecordingWorktrees extends WorktreeManager {
        private final List<String> calls = new ArrayList<>();
        private final boolean failPreserve;

        RecordingWorktrees(boolean failPreserve) {
            super(System.getProperty("java.io.tmpdir"));
            this.failPreserve = failPreserve;
        }

        @Override
        public boolean exists(String worktreePath) {
            return true;
        }

        @Override
        public Optional<String> preserve(String worktreePath) throws WorktreeException {
            calls.add("preserve");
            if (failPreserve) {
                throw new WorktreeException("commit failed");
            }
            return Optional.of("loom/saved");
        }

        @Override
        public boolean cleanup(String worktreePath) {
            calls.add("cleanup");
            return true;
        }

        @Override
        public Optional<String> recoverSession(String sessionId) {
            calls.add("recover " + sessionId);
            return Optional.of("loom/session-" + sessionId);
        }
    }

    private AgentExecution running(String worktreePath) {
        AgentExecution execution = new AgentExecution();
        execution.setNodeId("n1");
        execution.setStatus(AgentExecutionStatus.RUNNING);
        execution.setBackendSessionId("acp-1");
        execution.setWorktreePath(worktreePath);
        when(executions.findAll()).thenReturn(List.of(execution));
        return execution;
    }

    @Test
    void interruptedExecutionAndSessionAreFailedAndItsWorkIsSaved() {
        AgentExecution execution = running("/wt/n1");
        Session session = new Session();
        session.setStatus(SessionStatus.RUNNING);
        when(sessions.findByStatus(SessionStatus.RUNNING)).thenReturn(List.of(session));
        RecordingWorktrees worktrees = new RecordingWorktrees(false);

        new StartupReconciler(executions, sessions, worktrees).reconcile();

        assertThat(execution.getStatus()).isEqualTo(AgentExecutionStatus.FAILED);
        assertThat(execution.getOutput()).contains("acp-1").contains("branch loom/saved");
        assertThat(worktrees.calls).containsExactly("preserve", "cleanup");
        assertThat(session.getStatus()).isEqualTo(SessionStatus.FAILED);
        // Retention (POST /sessions/prune) skips RUNNING sessions and dates the rest by this.
        assertThat(session.getCompletedAt()).isNotNull();
        verify(executions).save(execution);
        verify(sessions).save(session);
    }

    @Test
    void worktreeIsKeptWhenItsWorkCannotBeSaved() {
        AgentExecution execution = running("/wt/n1");
        RecordingWorktrees worktrees = new RecordingWorktrees(true);

        new StartupReconciler(executions, sessions, worktrees).reconcile();

        assertThat(execution.getOutput()).contains("kept for inspection");
        assertThat(worktrees.calls).containsExactly("preserve");
    }

    @Test
    void worktreeKeptByAFinishedExecutionIsSavedAtStartup() {
        AgentExecution execution = running("/wt/n1");
        execution.setStatus(AgentExecutionStatus.COMPLETED);
        RecordingWorktrees worktrees = new RecordingWorktrees(false);

        new StartupReconciler(executions, sessions, worktrees).reconcile();

        assertThat(worktrees.calls).containsExactly("preserve", "cleanup");
        assertThat(execution.getStatus()).isEqualTo(AgentExecutionStatus.COMPLETED);
    }

    @Test
    void everySessionsWorktreeIsRecovered() {
        when(executions.findAll()).thenReturn(List.of());
        Session session = new Session();
        session.setId("s1");
        when(sessions.findAll()).thenReturn(List.of(session));
        RecordingWorktrees worktrees = new RecordingWorktrees(false);

        new StartupReconciler(executions, sessions, worktrees).reconcile();

        assertThat(worktrees.calls).containsExactly("recover s1");
    }

    @Test
    void finishedExecutionsAreLeftAlone() {
        AgentExecution execution = running(null);
        execution.setStatus(AgentExecutionStatus.COMPLETED);

        new StartupReconciler(executions, sessions, null).reconcile();

        assertThat(execution.getStatus()).isEqualTo(AgentExecutionStatus.COMPLETED);
    }
}
