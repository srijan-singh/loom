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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.AgentDefinition;
import com.loom.domain.AgentExecution;
import com.loom.domain.AgentExecutionStatus;
import com.loom.domain.Session;
import com.loom.domain.WorkflowNode;
import com.loom.domain.WorkspaceKnowledge;
import com.loom.engine.SessionWorkspaces;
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

    /** Most characters of workspace knowledge put in one prompt; the newest entries win. */
    private static final int MAX_KNOWLEDGE_CHARS = 50_000;

    private final AgentBackend backend;
    private final SSEManager sseManager;
    private final WorkspaceKnowledgeRepository knowledgeRepository;
    private final AgentExecutionRepository executionRepository;
    private final SessionRepository sessionRepository;
    private final AgentRepository agentRepository;
    private final ReportWriter reportWriter;
    private final EventTranslator eventTranslator = new EventTranslator();
    private final ObjectMapper mapper = new ObjectMapper();

    /** Where sessions and their parallel nodes work on disk. */
    private final SessionWorkspaces workspaces = new SessionWorkspaces();

    /**
     * Reports why the agent cannot take work yet ({@code null} when it can); {@code null} disables
     * the check. Lets the connection's verification decide before any node runs.
     */
    private volatile Supplier<String> readiness;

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

    /** How long ending a session waits for a node that is still stopping. Tests shorten it. */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    long endSettleSeconds = 30;

    /** Loom session id → requests its agents may approve without asking. */
    private final ConcurrentHashMap<String, ApprovalLevel> autoApprovals =
            new ConcurrentHashMap<>();

    /** "{sessionId}::{nodeId}" → backend session id while a node runs, so it can be aborted. */
    private final ConcurrentHashMap<String, String> activeBackendSessions =
            new ConcurrentHashMap<>();

    /** "{sessionId}::{nodeId}" → open permission request ids the user has not answered yet. */
    private final ConcurrentHashMap<String, Set<String>> pendingPermissions =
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
     * Gives each session, and each parallel node, its own git worktree. Optional; without it
     * sessions have no worktree and parallel nodes are refused.
     */
    public AgentNodeExecutor withWorktreeManager(WorktreeManager manager) {
        workspaces.setManager(manager);
        return this;
    }

    /**
     * Sets the git repository root that worktrees branch from and that agents work in. Callers
     * validate it (see {@link WorktreeManager#resolveRepoRoot}). {@code null} when none was
     * selected, which makes nodes fail rather than guess a directory.
     */
    public AgentNodeExecutor withRepoRoot(String root) {
        workspaces.setRepoRoot(root);
        return this;
    }

    /** Sets what the session's agents may do without asking; {@code null} clears it. */
    public void setAutoApprove(String sessionId, ApprovalLevel level) {
        if (level == null) {
            autoApprovals.remove(sessionId);
        } else {
            autoApprovals.put(sessionId, level);
        }
    }

    /**
     * Opens the session's own worktree, on a branch of its own, for its nodes to work in. Does
     * nothing without a repository.
     *
     * @throws IllegalStateException if the worktree cannot be created
     */
    public void beginSession(String sessionId) {
        workspaces.open(sessionId);
    }

    /**
     * Merges the work of parallel nodes that ended since the last call into the session's branch.
     * Only nodes in {@code completed} are merged.
     */
    public SessionWorkspaces.MergeReport mergeWorkerWork(String sessionId, Set<String> completed) {
        return workspaces.mergeWorkerWork(sessionId, completed);
    }

    /**
     * Closes the session's worktree. The work stays on the session's branch. If a node of the
     * session has not stopped writing (an abort is not confirmed until the attempt ends), the
     * worktree is left as it is for startup recovery instead of being removed under it.
     *
     * @return that branch, or empty when the session changed nothing (or none was open) or the
     *     worktree was kept
     */
    public Optional<String> endSession(String sessionId) {
        if (!allAttemptsEnded(sessionId)) {
            log.error(
                    "Session {}: a node is still running, so its worktree is kept for recovery",
                    sessionId);
            return Optional.empty();
        }
        return workspaces.close(sessionId);
    }

    /** Waits (briefly) for every attempt of the session to end; {@code false} if one did not. */
    private boolean allAttemptsEnded(String sessionId) {
        String prefix = sessionId + "::";
        boolean interrupted = Thread.interrupted();
        try {
            for (Map.Entry<String, Attempt> e : attempts.entrySet()) {
                if (e.getKey().startsWith(prefix)
                        && !e.getValue().settled.await(endSettleSeconds, TimeUnit.SECONDS)) {
                    return false;
                }
            }
            return true;
        } catch (InterruptedException ie) {
            interrupted = true;
            return false;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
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
        return executeNode(sessionId, node, inputContext, isolated, NodeBrief.NONE);
    }

    /**
     * As {@link #executeNode(String, WorkflowNode, String, boolean)}, with the executor's brief.
     */
    public String executeNode(
            String sessionId,
            WorkflowNode node,
            String inputContext,
            boolean isolated,
            NodeBrief brief) {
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
                Result result =
                        prompt(session, node, agent, execution, inputContext, isolated, brief);
                String output = result.text();
                // The timeout decision (abortNode) and this result must not both take effect.
                if (!attempt.claim() || Thread.currentThread().isInterrupted()) {
                    throw new IllegalStateException("cancelled");
                }
                completeExecution(session, node, agent, execution, result);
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
     * Whether the node is blocked on a permission request the user has not answered yet. Its time
     * budget does not run meanwhile: the wait is the user's, not the agent's.
     */
    public boolean isAwaitingPermission(String sessionId, String nodeId) {
        Set<String> open = pendingPermissions.get(key(sessionId, nodeId));
        return open != null && !open.isEmpty();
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

    /** Whether the node's attempt is still running, e.g. it did not stop when it was aborted. */
    public boolean isRunning(String sessionId, String nodeId) {
        return attempts.containsKey(key(sessionId, nodeId));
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
            if (kept != null && workspaces.worktreeExists(kept)) {
                workspaces.removeEarlierAttempt(kept);
                if (workspaces.worktreeExists(kept)) {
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
        // A failure record must hold only this attempt's transcript, not the earlier one's. This
        // also covers an earlier attempt that failed before it had a backend session or worktree.
        execution.setOutput(null);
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

    /**
     * What a prompt produced: the agent's own {@code text}, and the {@code transcript}, which also
     * records the tool calls and results made along the way.
     */
    private record Result(String text, String transcript) {}

    /** Runs the prompt, inside a per-node worktree when {@code isolated}. */
    private Result prompt(
            Session session,
            WorkflowNode node,
            AgentDefinition agent,
            AgentExecution execution,
            String inputContext,
            boolean isolated,
            NodeBrief brief) {
        // The path is recorded as soon as the directory exists, so startup recovery can find it
        // even if initialization fails or the engine stops before the agent session exists.
        String worktreePath =
                isolated
                        ? workspaces.createNodeWorktree(
                                session.getId(),
                                node.getId(),
                                execution.getId(),
                                path -> {
                                    execution.setWorktreePath(path);
                                    executionRepository.save(execution);
                                })
                        : null;
        try {
            return promptIn(session, node, agent, execution, inputContext, worktreePath, brief);
        } finally {
            if (worktreePath != null) {
                workspaces.removeNodeWorktree(session.getId(), node.getId(), worktreePath);
            }
        }
    }

    /** Opens a backend session, sends the prompt and returns the collected output. */
    private Result promptIn(
            Session session,
            WorkflowNode node,
            AgentDefinition agent,
            AgentExecution execution,
            String inputContext,
            String worktreePath,
            NodeBrief brief) {
        String backendSessionId =
                createBackendSession(agent, session.getId(), worktreePath, brief.autoApprove());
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
            StringBuilder transcript = new StringBuilder();
            AtomicReference<String> error = new AtomicReference<>();
            try {
                Consumer<String> turn =
                        text -> {
                            backend.sendPrompt(
                                    backendSessionId,
                                    text,
                                    event ->
                                            onEvent(
                                                    event,
                                                    session,
                                                    node,
                                                    output,
                                                    transcript,
                                                    error));
                            if (Thread.currentThread().isInterrupted()) {
                                throw new IllegalStateException("cancelled");
                            }
                            if (error.get() != null) {
                                throw new IllegalStateException(error.get());
                            }
                        };
                turn.accept(buildPrompt(agent, session, inputContext, brief));
                if (brief.verifyPrompt() != null) {
                    // The session is still open: the check turn's reply is the result.
                    String firstAnswer = output.toString();
                    output.setLength(0);
                    appendLine(transcript, "[format check]");
                    // The live stream gets the boundary too, but it is not part of the result.
                    broadcast(
                            eventTranslator.translate(
                                    AgentBackendEvent.token("\n[format check]\n"),
                                    node.getId(),
                                    session.getId()));
                    turn.accept(brief.verifyPrompt());
                    if (output.toString().isBlank()) {
                        output.setLength(0);
                        output.append(firstAnswer);
                    }
                }
                return new Result(output.toString(), transcript.toString());
            } catch (RuntimeException e) {
                if (transcript.length() > 0) {
                    execution.setOutput(transcript.toString());
                }
                throw e;
            }
        } finally {
            activeBackendSessions.remove(activeKey);
            pendingPermissions.remove(activeKey);
            backend.endSession(backendSessionId);
        }
    }

    private String createBackendSession(
            AgentDefinition agent, String sessionId, String worktreePath, ApprovalLevel override) {
        String directory = worktreePath;
        if (directory == null) {
            directory = workspaces.directoryFor(sessionId);
        }
        if (directory == null) {
            directory = workspaces.repoRoot();
        }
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
                            .model(agent.getModel())
                            .autoApprove(override != null ? override : autoApprovals.get(sessionId))
                            .build());
        } catch (AgentBackendException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** Role description, then input context, then the workspace's accumulated knowledge. */
    private String buildPrompt(
            AgentDefinition agent, Session session, String inputContext, NodeBrief brief) {
        StringBuilder prompt = new StringBuilder();
        if (agent.getRoleDescription() != null) {
            prompt.append(agent.getRoleDescription());
        }
        if (agent.getGuardrails() != null && !agent.getGuardrails().isBlank()) {
            if (prompt.length() > 0) {
                prompt.append("\n\n");
            }
            prompt.append("## Guardrails\n").append(agent.getGuardrails());
        }
        if (agent.getSuggestedTools() != null && !agent.getSuggestedTools().isEmpty()) {
            if (prompt.length() > 0) {
                prompt.append("\n\n");
            }
            prompt.append("## Suggested tools\nIf they are available, prefer these MCP servers,")
                    .append(" tools and skills: ")
                    .append(String.join(", ", agent.getSuggestedTools()))
                    .append(". These are suggestions, not restrictions.");
        }
        if (brief.promptNote() != null) {
            if (prompt.length() > 0) {
                prompt.append("\n\n");
            }
            prompt.append(brief.promptNote());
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
        knowledge = selectKnowledge(knowledge, inputContext);
        if (!knowledge.isEmpty()) {
            prompt.append("\n\n## Workspace Knowledge\n");
            for (WorkspaceKnowledge k : knowledge) {
                prompt.append("### ").append(k.getTitle()).append("\n");
                prompt.append(k.getContent()).append("\n\n");
            }
        }
        return prompt.toString();
    }

    /**
     * The newest knowledge that fits {@link #MAX_KNOWLEDGE_CHARS}, oldest first. An entry equal to
     * the input context is left out: a chain node's input is its predecessor's output, which is
     * also stored as that node's report, so it would be sent twice.
     */
    private static List<WorkspaceKnowledge> selectKnowledge(
            List<WorkspaceKnowledge> all, String inputContext) {
        List<WorkspaceKnowledge> newestFirst = new ArrayList<>(all);
        newestFirst.sort(Comparator.comparingLong(WorkspaceKnowledge::getCreatedAt).reversed());
        List<WorkspaceKnowledge> kept = new ArrayList<>();
        int used = 0;
        for (WorkspaceKnowledge k : newestFirst) {
            String content = k.getContent() == null ? "" : k.getContent();
            if (content.equals(inputContext)) {
                continue;
            }
            used += content.length();
            if (used > MAX_KNOWLEDGE_CHARS) {
                break;
            }
            kept.add(k);
        }
        Collections.reverse(kept);
        return kept;
    }

    private void onEvent(
            AgentBackendEvent event,
            Session session,
            WorkflowNode node,
            StringBuilder output,
            StringBuilder transcript,
            AtomicReference<String> error) {
        if (event.getType() == AgentBackendEvent.Type.TOKEN && event.getToken() != null) {
            output.append(event.getToken());
            transcript.append(event.getToken());
        } else if (event.getType() == AgentBackendEvent.Type.TOOL_CALL) {
            appendLine(
                    transcript, "[tool call] " + event.getToolName() + " " + event.getToolInput());
        } else if (event.getType() == AgentBackendEvent.Type.TOOL_RESULT) {
            appendLine(
                    transcript,
                    "[tool result] " + event.getToolName() + ": " + event.getToolResult());
        } else if (event.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST) {
            appendLine(transcript, "[permission requested] " + event.getPermissionDescription());
            if (event.getRequestId() != null) {
                pendingPermissions
                        .computeIfAbsent(
                                key(session.getId(), node.getId()),
                                k -> ConcurrentHashMap.newKeySet())
                        .add(event.getRequestId());
            }
        } else if (event.getType() == AgentBackendEvent.Type.PERMISSION_RESOLVED) {
            appendLine(
                    transcript,
                    "[permission "
                            + event.getPermissionDecision()
                            + "] "
                            + (event.getPermissionDescription() == null
                                    ? ""
                                    : event.getPermissionDescription()));
            if (event.getRequestId() != null) {
                Set<String> open = pendingPermissions.get(key(session.getId(), node.getId()));
                if (open != null) {
                    open.remove(event.getRequestId());
                }
            }
        } else if (event.getType() == AgentBackendEvent.Type.SESSION_END_ERROR) {
            String msg =
                    event.getErrorMessage() != null
                            ? event.getErrorMessage()
                            : "agent session ended with an error";
            error.set(msg);
            appendLine(transcript, "[error] " + msg);
        }
        WorkflowEvent translated = eventTranslator.translate(event, node.getId(), session.getId());
        if (translated != null) {
            broadcast(translated);
        }
    }

    /** Appends {@code line} on a line of its own, followed by a line break. */
    private static void appendLine(StringBuilder text, String line) {
        if (text.length() > 0 && text.charAt(text.length() - 1) != '\n') {
            text.append('\n');
        }
        text.append(line).append('\n');
    }

    private void completeExecution(
            Session session,
            WorkflowNode node,
            AgentDefinition agent,
            AgentExecution execution,
            Result result) {
        String output = result.text();
        execution.setStatus(AgentExecutionStatus.COMPLETED);
        execution.setOutput(result.transcript());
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
        String existing = execution.getOutput();
        if (existing != null && !existing.isBlank()) {
            if (reason != null && !reason.isBlank() && !existing.contains(reason)) {
                execution.setOutput(existing + (existing.endsWith("\n") ? "" : "\n") + reason);
            }
        } else {
            execution.setOutput(reason);
        }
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
