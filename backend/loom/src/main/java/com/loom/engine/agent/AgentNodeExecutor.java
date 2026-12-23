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

import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.AgentDefinition;
import com.loom.domain.AgentExecution;
import com.loom.domain.AgentExecutionStatus;
import com.loom.domain.Session;
import com.loom.domain.WorkflowNode;
import com.loom.domain.WorkspaceKnowledge;
import com.loom.engine.WorktreeManager;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.AgentRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import com.loom.transport.SSEManager;

/**
 * Executes one workflow node through the {@link AgentBackend} port (see D-009):
 *
 * <ol>
 *   <li>Opens a backend session for the node
 *   <li>Sends the role description, input context and workspace knowledge as the prompt
 *   <li>Translates backend events to SSE events via {@link EventTranslator}
 *   <li>Persists the execution record and writes the report via {@link ReportWriter}
 * </ol>
 *
 * It does not modify session status — the caller ({@code WorkflowEngine}) owns that.
 */
@Slf4j
public class AgentNodeExecutor {

    private final AgentBackend backend;
    private final SSEManager sseManager;
    private final WorkspaceKnowledgeRepository knowledgeRepository;
    private final AgentExecutionRepository executionRepository;
    private final SessionRepository sessionRepository;
    private final AgentRepository agentRepository;
    private final ReportWriter reportWriter;
    private final EventTranslator eventTranslator = new EventTranslator();
    private final ObjectMapper mapper = new ObjectMapper();

    /** Creates per-node worktrees for parallel nodes; {@code null} disables isolation. */
    private volatile WorktreeManager worktreeManager;

    /**
     * Reports why the agent cannot take work yet ({@code null} when it can); {@code null} disables
     * the check. Lets the connection's verification decide before any node runs.
     */
    private volatile Supplier<String> readiness;

    /**
     * Validated git repository worker worktrees are created from and agents work in; {@code null}
     * when none was selected, which makes isolated nodes fail rather than guess a directory.
     */
    private volatile String repoRoot;

    /**
     * One run of a node. Whoever first moves it out of {@code RUNNING} owns the node's terminal
     * state: the attempt itself (to commit its result or failure) or {@link #abortNode} (timeout or
     * cancel). No lock is held while the owner persists or broadcasts.
     */
    private static final class Attempt {
        private enum State {
            RUNNING,
            COMMITTING,
            REVOKED
        }

        private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);

        /** Released once the attempt has fully ended, worktree handling included. */
        private final CountDownLatch settled = new CountDownLatch(1);

        /** Claims the terminal write for the attempt; {@code false} once it was revoked. */
        boolean claim() {
            return state.compareAndSet(State.RUNNING, State.COMMITTING)
                    || state.get() == State.COMMITTING;
        }

        /** {@code true} when the attempt is revoked, {@code false} when it already claimed. */
        boolean revoke() {
            return state.compareAndSet(State.RUNNING, State.REVOKED)
                    || state.get() == State.REVOKED;
        }
    }

    /** "{sessionId}::{nodeId}" → the attempt currently running that node. */
    private final ConcurrentHashMap<String, Attempt> attempts = new ConcurrentHashMap<>();

    /** "{sessionId}::{nodeId}" → backend session id while a node runs, so it can be aborted. */
    private final ConcurrentHashMap<String, String> activeBackendSessions =
            new ConcurrentHashMap<>();

    /**
     * @param backend the coding-agent backend, or {@code null} when none is configured; nodes then
     *     fail with a descriptive error
     */
    public AgentNodeExecutor(
            AgentBackend backend,
            SSEManager sseManager,
            WorkspaceKnowledgeRepository knowledgeRepository,
            AgentExecutionRepository executionRepository,
            SessionRepository sessionRepository,
            AgentRepository agentRepository) {
        this.backend = backend;
        this.sseManager = sseManager;
        this.knowledgeRepository = knowledgeRepository;
        this.executionRepository = executionRepository;
        this.sessionRepository = sessionRepository;
        this.agentRepository = agentRepository;
        this.reportWriter = new ReportWriter(knowledgeRepository);
    }

    /**
     * Gives parallel nodes their own git worktree. Optional; without it every node shares the
     * agent's default working directory.
     */
    public AgentNodeExecutor withWorktreeManager(WorktreeManager manager) {
        this.worktreeManager = manager;
        return this;
    }

    /**
     * Sets the git repository root that isolated worktrees branch from and that agents work in.
     * Callers validate it (see {@link WorktreeManager#resolveRepoRoot}).
     */
    public AgentNodeExecutor withRepoRoot(String root) {
        this.repoRoot = root;
        return this;
    }

    /**
     * Refuses nodes while the agent connection is not ready (still connecting, being verified, or
     * failed), so no work reaches an agent whose verification is still undecided.
     */
    public AgentNodeExecutor withReadiness(Supplier<String> notReadyReason) {
        this.readiness = notReadyReason;
        return this;
    }

    /** Runs the node in the agent's default (shared) working directory. */
    public String executeNode(String sessionId, WorkflowNode node, String inputContext) {
        return executeNode(sessionId, node, inputContext, false);
    }

    /**
     * Runs the node's agent and returns its output text.
     *
     * @param sessionId id of the active Loom session
     * @param node the workflow node to execute
     * @param inputContext the context passed as input to the node
     * @param isolated {@code true} when the node runs in parallel with siblings: it then gets its
     *     own git worktree, removed once the node ends and its changes are saved on a {@code
     *     loom/...} branch. Sequential nodes keep the shared directory. If the worktree cannot be
     *     created the node fails: parallel workers never share a directory.
     * @return the agent's output, possibly empty
     * @throws RuntimeException if the session or agent is missing, no agent is connected or ready,
     *     isolation was requested but unavailable, or the backend reports an error
     */
    public String executeNode(
            String sessionId, WorkflowNode node, String inputContext, boolean isolated) {
        Session session =
                sessionRepository
                        .findById(sessionId)
                        .orElseThrow(
                                () -> new IllegalStateException("session not found: " + sessionId));
        AgentDefinition agent =
                agentRepository
                        .findById(node.getAgentDefinitionId())
                        .orElseThrow(
                                () ->
                                        new IllegalStateException(
                                                "agent not found: " + node.getAgentDefinitionId()));
        if (backend == null) {
            throw new IllegalStateException("no coding agent is connected");
        }
        Supplier<String> check = readiness;
        String notReady = check == null ? null : check.get();
        if (notReady != null) {
            throw new IllegalStateException(notReady);
        }

        String attemptKey = key(sessionId, node.getId());
        Attempt attempt = new Attempt();
        attempts.put(attemptKey, attempt);
        try {
            AgentExecution execution = startExecution(session, node, agent, inputContext);
            try {
                String output = prompt(session, node, agent, execution, inputContext, isolated);
                // The timeout decision (abortNode) and this result must not both take effect.
                if (!attempt.claim() || Thread.currentThread().isInterrupted()) {
                    throw new IllegalStateException("cancelled");
                }
                completeExecution(session, node, agent, execution, output);
                return output;
            } catch (RuntimeException e) {
                if (attempt.claim()) {
                    markExecutionFailed(execution, e.getMessage());
                }
                throw e;
            }
        } finally {
            attempts.remove(attemptKey, attempt);
            attempt.settled.countDown();
        }
    }

    /**
     * Aborts the backend session currently running for this node, if any. Safe to call from any
     * thread; never throws.
     *
     * @return {@code true} when the node is now aborted, so its attempt will not publish a result;
     *     {@code false} when the attempt had already claimed its result, which then stands
     */
    public boolean abortNode(String sessionId, String nodeId) {
        Attempt attempt = attempts.get(key(sessionId, nodeId));
        boolean aborted = attempt == null || attempt.revoke();
        String backendSessionId = activeBackendSessions.remove(key(sessionId, nodeId));
        if (backend == null || backendSessionId == null) {
            return aborted;
        }
        try {
            backend.abort(backendSessionId);
        } catch (RuntimeException e) {
            log.warn(
                    "AgentBackend.abort threw for backendSession={} session={} node={}: {}",
                    backendSessionId,
                    sessionId,
                    nodeId,
                    e.getMessage());
        }
        return aborted;
    }

    /**
     * Waits until the node's running attempt has ended, including saving and removing its worktree,
     * so the caller can record a terminal status that is true. Gives up after {@code maxSeconds}.
     */
    public void awaitSettled(String sessionId, String nodeId, long maxSeconds) {
        Attempt attempt = attempts.get(key(sessionId, nodeId));
        if (attempt == null) {
            return;
        }
        try {
            if (!attempt.settled.await(maxSeconds, TimeUnit.SECONDS)) {
                log.warn(
                        "Node {} of session {} did not settle in {}s",
                        nodeId,
                        sessionId,
                        maxSeconds);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private AgentExecution startExecution(
            Session session, WorkflowNode node, AgentDefinition agent, String inputContext) {
        AgentExecution execution =
                executionRepository
                        .findBySessionIdAndNodeId(session.getId(), node.getId())
                        .orElseGet(AgentExecution::new);
        if (execution.getBackendSessionId() != null || execution.getWorktreePath() != null) {
            log.warn(
                    "Retrying node {} of session {}: replacing earlier attempt's backendSession={}"
                            + " worktree={}",
                    node.getId(),
                    session.getId(),
                    execution.getBackendSessionId(),
                    execution.getWorktreePath());
            // Clearing the row would drop the only record of a worktree an earlier attempt kept.
            // Save its work (and remove it) first; if that is not possible, keep the row naming it
            // and refuse the retry until the work is dealt with. Startup recovery retries it too.
            String kept = execution.getWorktreePath();
            WorktreeManager manager = worktreeManager;
            if (kept != null && manager != null && manager.exists(kept)) {
                removeWorktree(node, kept);
                if (manager.exists(kept)) {
                    throw new IllegalStateException(
                            """
                            worktree %s from an earlier attempt of node %s still holds work \
                            that could not be saved; recover or remove it before retrying"""
                                    .formatted(kept, node.getId()));
                }
            }
            // The record describes the attempt now running, which is what startup recovery reads.
            execution.setBackendSessionId(null);
            execution.setWorktreePath(null);
        }
        execution.setSessionId(session.getId());
        execution.setNodeId(node.getId());
        execution.setAgentDefinitionId(agent.getId());
        execution.setStatus(AgentExecutionStatus.RUNNING);
        execution.setInputContext(inputContext);
        if (execution.getStartedAt() == 0) {
            execution.setStartedAt(System.currentTimeMillis());
        }
        executionRepository.save(execution);
        return execution;
    }

    /** Runs the prompt, inside a per-node worktree when {@code isolated}. */
    private String prompt(
            Session session,
            WorkflowNode node,
            AgentDefinition agent,
            AgentExecution execution,
            String inputContext,
            boolean isolated) {
        String worktreePath = isolated ? createWorktree(node, execution) : null;
        try {
            if (worktreePath != null) {
                // Recorded before anything else happens, so startup recovery can find the
                // directory even if the engine stops before the agent session exists.
                execution.setWorktreePath(worktreePath);
                executionRepository.save(execution);
            }
            return promptIn(session, node, agent, execution, inputContext, worktreePath);
        } finally {
            if (worktreePath != null) {
                removeWorktree(node, worktreePath);
            }
        }
    }

    /** Removes the worktree once its work is saved on a branch; keeps it if saving fails. */
    private void removeWorktree(WorkflowNode node, String worktreePath) {
        // A timed-out node is interrupted; git must still be able to save its work.
        boolean interrupted = Thread.interrupted();
        try {
            worktreeManager
                    .preserve(worktreePath)
                    .ifPresent(
                            branch ->
                                    log.info(
                                            "Work from node {} kept on branch {}",
                                            node.getId(),
                                            branch));
            if (!worktreeManager.cleanup(worktreePath)) {
                log.error("Worktree {} could not be removed and is kept", worktreePath);
            }
        } catch (WorktreeManager.WorktreeException e) {
            log.error(
                    "Could not preserve work in {}; keeping the worktree for recovery: {}",
                    worktreePath,
                    e.getMessage());
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * The new worktree's path; throws when isolation was requested but cannot be provided. Every
     * attempt gets its own directory, so a worktree kept from an earlier attempt never blocks it.
     */
    private String createWorktree(WorkflowNode node, AgentExecution execution) {
        WorktreeManager manager = worktreeManager;
        String repo = repoRoot;
        if (manager == null || repo == null) {
            throw new IllegalStateException(
                    "node "
                            + node.getId()
                            + " needs an isolated worktree, but no git repository is selected");
        }
        try {
            return manager.create(node.getId(), execution.getId(), repo);
        } catch (WorktreeManager.WorktreeException e) {
            throw new IllegalStateException(
                    "could not create a worktree for node " + node.getId() + ": " + e.getMessage(),
                    e);
        }
    }

    /** Opens a backend session, sends the prompt and returns the collected output. */
    private String promptIn(
            Session session,
            WorkflowNode node,
            AgentDefinition agent,
            AgentExecution execution,
            String inputContext,
            String worktreePath) {
        String backendSessionId = createBackendSession(agent, worktreePath);
        String activeKey = key(session.getId(), node.getId());
        activeBackendSessions.put(activeKey, backendSessionId);
        try {
            if (Thread.currentThread().isInterrupted()) {
                backend.abort(backendSessionId);
                throw new IllegalStateException("cancelled");
            }
            execution.setBackendSessionId(backendSessionId);
            execution.setWorktreePath(worktreePath);
            executionRepository.save(execution);
            backend.persistExecution(backendSessionId, worktreePath);

            StringBuilder output = new StringBuilder();
            AtomicReference<String> error = new AtomicReference<>();
            backend.sendPrompt(
                    backendSessionId,
                    buildPrompt(agent, session, inputContext),
                    event -> onEvent(event, session, node, output, error));

            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("cancelled");
            }
            if (error.get() != null) {
                throw new IllegalStateException(error.get());
            }
            return output.toString();
        } finally {
            activeBackendSessions.remove(activeKey);
        }
    }

    private String createBackendSession(AgentDefinition agent, String worktreePath) {
        String directory = worktreePath != null ? worktreePath : repoRoot;
        if (directory == null) {
            // Never let the backend guess a directory: it could be somewhere the operator did not
            // select.
            throw new IllegalStateException(
                    "no git repository is selected for the agent to work in");
        }
        try {
            return backend.createSession(
                    AgentSessionRequest.builder()
                            .agentId(agent.getId())
                            .worktreePath(directory)
                            .build());
        } catch (AgentBackendException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** Role description, then input context, then the workspace's accumulated knowledge. */
    private String buildPrompt(AgentDefinition agent, Session session, String inputContext) {
        StringBuilder prompt = new StringBuilder();
        if (agent.getRoleDescription() != null) {
            prompt.append(agent.getRoleDescription());
        }
        if (inputContext != null && !inputContext.isBlank()) {
            if (prompt.length() > 0) {
                prompt.append("\n\n");
            }
            prompt.append(inputContext);
        }
        List<WorkspaceKnowledge> knowledge =
                session.getWorkspaceId() != null
                        ? knowledgeRepository.findByWorkspaceId(session.getWorkspaceId())
                        : Collections.emptyList();
        if (!knowledge.isEmpty()) {
            prompt.append("\n\n## Workspace Knowledge\n");
            for (WorkspaceKnowledge k : knowledge) {
                prompt.append("### ").append(k.getTitle()).append("\n");
                prompt.append(k.getContent()).append("\n\n");
            }
        }
        return prompt.toString();
    }

    private void onEvent(
            AgentBackendEvent event,
            Session session,
            WorkflowNode node,
            StringBuilder output,
            AtomicReference<String> error) {
        if (event.getType() == AgentBackendEvent.Type.TOKEN && event.getToken() != null) {
            output.append(event.getToken());
        } else if (event.getType() == AgentBackendEvent.Type.SESSION_END_ERROR) {
            error.set(
                    event.getErrorMessage() != null
                            ? event.getErrorMessage()
                            : "agent session ended with an error");
        }
        WorkflowEvent translated = eventTranslator.translate(event, node.getId(), session.getId());
        if (translated != null) {
            broadcast(translated);
        }
    }

    private void completeExecution(
            Session session,
            WorkflowNode node,
            AgentDefinition agent,
            AgentExecution execution,
            String output) {
        execution.setStatus(AgentExecutionStatus.COMPLETED);
        execution.setOutput(output);
        execution.setReport(output);
        execution.setCompletedAt(System.currentTimeMillis());
        executionRepository.save(execution);

        WorkspaceKnowledge report =
                reportWriter.write(execution, agent.getName(), session.getWorkspaceId(), output);
        broadcast(
                WorkflowEvent.builder()
                        .eventType(EventType.AGENT_REPORT_WRITTEN)
                        .sessionId(session.getId())
                        .data(
                                mapper.valueToTree(
                                        Map.of(
                                                "nodeId", node.getId(),
                                                "knowledgeId", report.getId(),
                                                "title", report.getTitle(),
                                                "agentId", agent.getId())))
                        .build());
    }

    private void markExecutionFailed(AgentExecution execution, String reason) {
        execution.setStatus(AgentExecutionStatus.FAILED);
        execution.setOutput(reason);
        execution.setCompletedAt(System.currentTimeMillis());
        executionRepository.save(execution);
    }

    private void broadcast(WorkflowEvent event) {
        try {
            sseManager.broadcast(event);
        } catch (Exception e) {
            log.error(
                    "Failed to broadcast {} for session={}",
                    event.getEventType(),
                    event.getSessionId(),
                    e);
        }
    }

    private static String key(String sessionId, String nodeId) {
        return sessionId + "::" + nodeId;
    }
}
