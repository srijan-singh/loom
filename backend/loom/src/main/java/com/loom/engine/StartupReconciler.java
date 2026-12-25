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
 * written to the execution's output so an operator sees it before deciding to retry. The same goes
 * for a session's own worktree: its work is committed to the session's branch and logged.
 */
@Slf4j
public class StartupReconciler {

    private final AgentExecutionRepository executionRepository;
    private final SessionRepository sessionRepository;
    private final WorktreeManager worktreeManager;

    /**
     * @param worktreeManager manager owning the worktrees, or {@code null} when none are used
     */
    public StartupReconciler(
            AgentExecutionRepository executionRepository,
            SessionRepository sessionRepository,
            WorktreeManager worktreeManager) {
        this.executionRepository = executionRepository;
        this.sessionRepository = sessionRepository;
        this.worktreeManager = worktreeManager;
    }

    /** Fails interrupted executions and sessions. Call once at startup, before serving requests. */
    public void reconcile() {
        for (AgentExecution execution : executionRepository.findAll()) {
            if (AgentExecutionStatus.RUNNING.equals(execution.getStatus())) {
                interrupt(execution);
            } else if (keptWorktree(execution)) {
                // A finished attempt whose worktree could not be saved or removed at the time.
                log.warn(
                        "Execution {} (node {}): {}",
                        execution.getId(),
                        execution.getNodeId(),
                        settleWorktree(execution));
            }
        }
        for (Session session : sessionRepository.findByStatus(SessionStatus.RUNNING)) {
            session.setStatus(SessionStatus.FAILED);
            session.setCompletedAt(System.currentTimeMillis());
            sessionRepository.save(session);
            log.warn("Session {} was interrupted by an engine restart", session.getId());
        }
        recoverSessionWorktrees();
    }

    /**
     * A session's worktree holds what its agents wrote so far, uncommitted. If the engine stopped
     * mid-session it is still on disk: commit it to the session's branch and remove it.
     */
    private void recoverSessionWorktrees() {
        if (worktreeManager == null) {
            return;
        }
        for (Session session : sessionRepository.findAll()) {
            try {
                Optional<String> branch = worktreeManager.recoverSession(session.getId());
                if (branch.isPresent() && !branch.get().equals(session.getBranch())) {
                    session.setBranch(branch.get());
                    sessionRepository.save(session);
                    log.warn(
                            "Session {}: its work from before the restart is on branch {}",
                            session.getId(),
                            branch.get());
                }
                if (branch.isPresent()) {
                    // The record now has the branch, so the marker has done its job.
                    worktreeManager.clearSessionMarker(session.getId());
                }
            } catch (WorktreeManager.WorktreeException e) {
                log.error(
                        "Session {}: its worktree could not be recovered and was kept: {}",
                        session.getId(),
                        e.getMessage());
            }
        }
    }

    private boolean keptWorktree(AgentExecution execution) {
        return execution.getWorktreePath() != null
                && worktreeManager != null
                && worktreeManager.exists(execution.getWorktreePath());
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
        if (worktreeManager == null || !worktreeManager.exists(path)) {
            return "Its worktree " + path + " is not available to recover.";
        }
        Optional<String> branch;
        try {
            branch = worktreeManager.preserve(path);
        } catch (WorktreeManager.WorktreeException e) {
            return "Its worktree " + path + " was kept for inspection: " + e.getMessage();
        }
        String saved =
                branch.map(b -> "Its work was saved on branch " + b + ".")
                        .orElse("Its worktree held no changes.");
        return worktreeManager.cleanup(path)
                ? saved
                : saved + " The worktree could not be removed and remains at " + path + ".";
    }
}
