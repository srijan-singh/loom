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

import lombok.extern.slf4j.Slf4j;

import java.util.Optional;

import com.loom.domain.AgentExecution;
import com.loom.domain.AgentExecutionStatus;
import com.loom.domain.Session;
import com.loom.domain.SessionStatus;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.SessionRepository;

/**
 * Settles what a previous engine process left behind. The agent subprocess dies with the engine and
 * ACP sessions cannot be resumed, so an execution still {@code RUNNING} at startup can never
 * finish: it is marked {@code FAILED}, its session likewise, and any worktree it owned has its work
 * saved on a branch (or is kept for inspection) instead of being forgotten. What happened is
 * written to the execution's output so an operator sees it before deciding to retry.
 */
@Slf4j
public class StartupReconciler {

    private final AgentExecutionRepository executionRepository;
    private final SessionRepository sessionRepository;
    private final WorktreeManager worktreeManager;
    private final String repoPath;

    /**
     * @param worktreeManager manager owning the worktrees, or {@code null} when none are used
     * @param repoPath repository the worktrees were created from
     */
    public StartupReconciler(
            AgentExecutionRepository executionRepository,
            SessionRepository sessionRepository,
            WorktreeManager worktreeManager,
            String repoPath) {
        this.executionRepository = executionRepository;
        this.sessionRepository = sessionRepository;
        this.worktreeManager = worktreeManager;
        this.repoPath = repoPath;
    }

    /** Fails interrupted executions and sessions. Call once at startup, before serving requests. */
    public void reconcile() {
        for (AgentExecution execution : executionRepository.findAll()) {
            if (AgentExecutionStatus.RUNNING.equals(execution.getStatus())) {
                interrupt(execution);
            }
        }
        for (Session session : sessionRepository.findByStatus(SessionStatus.RUNNING)) {
            session.setStatus(SessionStatus.FAILED);
            session.setCompletedAt(System.currentTimeMillis());
            sessionRepository.save(session);
            log.warn("Session {} was interrupted by an engine restart", session.getId());
        }
    }

    private void interrupt(AgentExecution execution) {
        StringBuilder note =
                new StringBuilder("Interrupted by an engine restart; the attempt was not resumed.");
        if (execution.getBackendSessionId() != null) {
            note.append(" Agent session ")
                    .append(execution.getBackendSessionId())
                    .append(" ended with the previous engine process; changes it made may exist.");
        }
        if (execution.getWorktreePath() != null) {
            note.append(' ').append(settleWorktree(execution));
        }
        execution.setStatus(AgentExecutionStatus.FAILED);
        execution.setOutput(note.toString());
        execution.setCompletedAt(System.currentTimeMillis());
        executionRepository.save(execution);
        log.warn("Execution {} (node {}): {}", execution.getId(), execution.getNodeId(), note);
    }

    /** Saves the worktree's work on a branch and removes it; keeps it when that is not possible. */
    private String settleWorktree(AgentExecution execution) {
        String path = execution.getWorktreePath();
        if (worktreeManager == null
                || worktreeManager.find(execution.getNodeId(), execution.getId()).isEmpty()) {
            return "Its worktree " + path + " is not available to recover.";
        }
        try {
            Optional<String> branch =
                    worktreeManager.preserve(execution.getNodeId(), execution.getId());
            worktreeManager.cleanup(execution.getNodeId(), execution.getId(), repoPath);
            return branch.map(b -> "Its work was saved on branch " + b + ".")
                    .orElse("Its worktree held no changes and was removed.");
        } catch (WorktreeManager.WorktreeException e) {
            return "Its worktree " + path + " was kept for inspection: " + e.getMessage();
        }
    }
}
