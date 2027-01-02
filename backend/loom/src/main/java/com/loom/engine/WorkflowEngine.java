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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.LoomEnv;
import com.loom.domain.Session;
import com.loom.domain.SessionStatus;
import com.loom.domain.WorkflowDefinition;
import com.loom.engine.agent.AgentNodeExecutor;
import com.loom.engine.agent.ApprovalLevel;
import com.loom.engine.executor.ChainExecutor;
import com.loom.engine.executor.SupervisorDesk;
import com.loom.engine.executor.SupervisorExecutor;
import com.loom.engine.graph.ExecutionPlan;
import com.loom.engine.graph.GraphResolver;
import com.loom.engine.graph.InvalidWorkflowException;
import com.loom.engine.graph.SupervisorCharter;
import com.loom.engine.graph.SupervisorExecutionPlan;
import com.loom.engine.node.NodeRunner;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.SessionMessageRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkflowRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import com.loom.transport.SSEManager;

/**
 * Orchestrates the execution of a workflow session by resolving the {@link ExecutionPlan}, managing
 * per-node status transitions via {@link StateManager}, running each activated node on a bounded
 * thread pool with a configurable timeout, and broadcasting lifecycle SSE events.
 *
 * <p>Activation is condition-aware: only nodes reachable through a matched {@link
 * com.loom.domain.EdgeCondition} (ON_SUCCESS, ON_FAILURE, or ALWAYS) from the preceding node are
 * executed; all others are silently skipped.
 */
@Slf4j
public class WorkflowEngine {

    /** Sessions that can run at once; further sessions wait in a queue. */
    private static final int RUNNER_THREADS = 20;

    /** Nodes that can run at once across all sessions. */
    private static final int NODE_THREADS = 20;

    /** Overridable in tests by setting directly. Package-private by design. */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    long nodeTimeoutOverride = -1L;

    private final GraphResolver graphResolver;
    private final SessionRepository sessionRepository;
    private final WorkflowRepository workflowRepository;
    private final SSEManager sseManager;
    private final ObjectMapper mapper = new ObjectMapper();

    /** Prevents duplicate concurrent runs for the same session. */
    private final Set<String> activeSessions = ConcurrentHashMap.newKeySet();

    /** The thread running each active session, so it can be cancelled. */
    private final SessionRuns runs = new SessionRuns();

    private final NodeRunner nodeRunner;

    /** Thread pool for async session execution. */
    private final ExecutorService executor;

    private final ChainExecutor chainExecutor;
    private final SupervisorExecutor supervisorExecutor;

    /**
     * Constructs a WorkflowEngine with production-ready bounded thread pools.
     *
     * @param agentNodeExecutor executes individual workflow nodes through the agent backend
     * @param stateManager tracker for per-node execution status
     * @param graphResolver validator and topological sorter for workflow definitions
     * @param sessionRepository repository for reading and updating session records
     * @param workflowRepository repository for loading workflow definitions
     * @param executionRepository repository for persisting agent execution records
     * @param sseManager manager used to broadcast SSE events
     * @param knowledgeRepository repository for fetching workspace knowledge by session
     * @param messageRepository repository for the supervisor log
     */
    public WorkflowEngine(
            AgentNodeExecutor agentNodeExecutor,
            StateManager stateManager,
            GraphResolver graphResolver,
            SessionRepository sessionRepository,
            WorkflowRepository workflowRepository,
            AgentExecutionRepository executionRepository,
            SSEManager sseManager,
            WorkspaceKnowledgeRepository knowledgeRepository,
            SessionMessageRepository messageRepository) {
        this.graphResolver = graphResolver;
        this.sessionRepository = sessionRepository;
        this.workflowRepository = workflowRepository;
        this.sseManager = sseManager;

        ThreadFactory wfFactory =
                r -> {
                    Thread t = new Thread(r, "wf-runner");
                    t.setDaemon(true);
                    return t;
                };
        this.executor = fixedPool(RUNNER_THREADS, 100, wfFactory);

        ThreadFactory nodeFactory =
                r -> {
                    Thread t = new Thread(r, "wf-node-runner");
                    t.setDaemon(true);
                    return t;
                };
        ExecutorService nodeExecutor = fixedPool(NODE_THREADS, 200, nodeFactory);

        int workerThreads = LoomEnv.LOOM_WORKER_THREADS.getInt();
        ExecutorService workerExecutor =
                new ThreadPoolExecutor(
                        workerThreads,
                        workerThreads,
                        60L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(200),
                        nodeFactory,
                        new ThreadPoolExecutor.AbortPolicy());

        NodeRunner runner =
                new NodeRunner(agentNodeExecutor, stateManager, nodeExecutor, sseManager);
        this.nodeRunner = runner;
        this.chainExecutor =
                new ChainExecutor(stateManager, runner, sessionRepository, sseManager, runs);
        this.supervisorExecutor =
                new SupervisorExecutor(
                        stateManager,
                        runner,
                        workerExecutor,
                        knowledgeRepository,
                        sessionRepository,
                        sseManager,
                        runs,
                        messageRepository);
    }

    /** As above, with the supervisor log only broadcast, not stored. */
    public WorkflowEngine(
            AgentNodeExecutor agentNodeExecutor,
            StateManager stateManager,
            GraphResolver graphResolver,
            SessionRepository sessionRepository,
            WorkflowRepository workflowRepository,
            AgentExecutionRepository executionRepository,
            SSEManager sseManager,
            WorkspaceKnowledgeRepository knowledgeRepository) {
        this(
                agentNodeExecutor,
                stateManager,
                graphResolver,
                sessionRepository,
                workflowRepository,
                executionRepository,
                sseManager,
                knowledgeRepository,
                null);
    }

    // ── constructor for testing: accepts pre-built executors ─────────────────

    /**
     * Package-private constructor for tests. Accepts externally supplied executors so tests can
     * inject synchronous or deterministic thread pools without starting background threads.
     *
     * @param agentNodeExecutor executes individual workflow nodes through the agent backend
     * @param stateManager tracker for per-node execution status
     * @param graphResolver validator and topological sorter for workflow definitions
     * @param sessionRepository repository for reading and updating session records
     * @param workflowRepository repository for loading workflow definitions
     * @param executionRepository repository for persisting agent execution records
     * @param sseManager manager used to broadcast SSE events
     * @param executor executor used to submit full-session runs
     * @param nodeExecutor executor used to run individual node tasks with timeout
     */
    WorkflowEngine(
            AgentNodeExecutor agentNodeExecutor,
            StateManager stateManager,
            GraphResolver graphResolver,
            SessionRepository sessionRepository,
            WorkflowRepository workflowRepository,
            AgentExecutionRepository executionRepository,
            SSEManager sseManager,
            ExecutorService executor,
            ExecutorService nodeExecutor) {
        this.graphResolver = graphResolver;
        this.sessionRepository = sessionRepository;
        this.workflowRepository = workflowRepository;
        this.sseManager = sseManager;
        this.executor = executor;

        NodeRunner runner =
                new NodeRunner(agentNodeExecutor, stateManager, nodeExecutor, sseManager);
        this.nodeRunner = runner;
        this.chainExecutor =
                new ChainExecutor(stateManager, runner, sessionRepository, sseManager, runs);
        this.supervisorExecutor =
                new SupervisorExecutor(
                        stateManager,
                        runner,
                        executor,
                        null,
                        sessionRepository,
                        sseManager,
                        runs,
                        null);
    }

    /**
     * Package-private constructor for tests that also need the knowledgeRepository and
     * workerExecutor (used by SUPERVISOR tests).
     */
    WorkflowEngine(
            AgentNodeExecutor agentNodeExecutor,
            StateManager stateManager,
            GraphResolver graphResolver,
            SessionRepository sessionRepository,
            WorkflowRepository workflowRepository,
            AgentExecutionRepository executionRepository,
            SSEManager sseManager,
            ExecutorService executor,
            ExecutorService nodeExecutor,
            WorkspaceKnowledgeRepository knowledgeRepository,
            ExecutorService workerExecutor) {
        this.graphResolver = graphResolver;
        this.sessionRepository = sessionRepository;
        this.workflowRepository = workflowRepository;
        this.sseManager = sseManager;
        this.executor = executor;

        NodeRunner runner =
                new NodeRunner(agentNodeExecutor, stateManager, nodeExecutor, sseManager);
        this.nodeRunner = runner;
        this.chainExecutor =
                new ChainExecutor(stateManager, runner, sessionRepository, sseManager, runs);
        this.supervisorExecutor =
                new SupervisorExecutor(
                        stateManager,
                        runner,
                        workerExecutor,
                        knowledgeRepository,
                        sessionRepository,
                        sseManager,
                        runs,
                        null);
    }

    /** Where the user talks to a running supervisor. */
    public SupervisorDesk supervisorDesk() {
        return supervisorExecutor.desk();
    }

    /**
     * A pool that really has {@code threads} threads. A {@link ThreadPoolExecutor} only grows past
     * its core size when its queue is full, so a bounded queue with a larger maximum never gets
     * there: the pool stays at its core size and work waits in the queue.
     */
    private static ExecutorService fixedPool(int threads, int queueSize, ThreadFactory factory) {
        ThreadPoolExecutor pool =
                new ThreadPoolExecutor(
                        threads,
                        threads,
                        60L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(queueSize),
                        factory,
                        new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * Synchronous execution of the workflow for the given session. Intended to be called from a
     * background thread via {@link #runAsync}.
     *
     * @param sessionId id of the session to execute
     * @param inputContext initial prompt or context string passed to the first worker node
     */
    public void run(String sessionId, String inputContext) {
        // 1. Load session
        Optional<Session> sessionOpt = sessionRepository.findById(sessionId);
        if (sessionOpt.isEmpty()) {
            log.warn("WorkflowEngine: session not found: {}", sessionId);
            broadcast(sessionId, EventType.SESSION_FAILED, Map.of("error", "session not found"));
            return;
        }
        Session session = sessionOpt.get();

        // 2. Load workflow definition
        Optional<WorkflowDefinition> wfOpt =
                workflowRepository.findById(session.getWorkflowDefinitionId());
        if (wfOpt.isEmpty()) {
            failSession(session, "workflow definition not found");
            return;
        }
        WorkflowDefinition workflow = wfOpt.get();

        // 3. Resolve execution plan
        ExecutionPlan plan;
        try {
            plan = graphResolver.resolve(workflow);
        } catch (InvalidWorkflowException e) {
            log.warn(
                    "WorkflowEngine: invalid workflow for session={}: {}",
                    sessionId,
                    e.getMessage());
            failSession(session, e.getMessage());
            return;
        }

        // 4. Branch on plan type
        long timeoutSeconds = nodeTimeoutSeconds();
        // Read now, so editing the workflow changes the policy of the next session only.
        nodeRunner.setAutoApprove(
                sessionId,
                ApprovalLevel.parse(
                        workflow.getMetadata() == null
                                ? null
                                : workflow.getMetadata().get("autoApprove")));
        try {
            if (plan instanceof SupervisorExecutionPlan sup) {
                supervisorExecutor.run(
                        session,
                        sup,
                        inputContext,
                        timeoutSeconds,
                        SupervisorCharter.from(workflow.getMetadata()));
            } else {
                chainExecutor.run(session, plan, inputContext, timeoutSeconds);
            }
        } catch (RuntimeException e) {
            // An executor that dies (say, a review that cannot be stored) must not leave the
            // session RUNNING with no event to tell the clients.
            log.error("WorkflowEngine: run of session={} stopped", sessionId, e);
            failSession(session, String.valueOf(e.getMessage()));
        } finally {
            supervisorExecutor.desk().end(sessionId);
            nodeRunner.setAutoApprove(sessionId, null);
            // Normally the executor already closed it; if it died, the worktree is not left open.
            // Its branch holds the session's work, so it is recorded before anything else is lost.
            nodeRunner.endSession(sessionId).ifPresent(branch -> recordBranch(sessionId, branch));
        }
    }

    private void recordBranch(String sessionId, String branch) {
        try {
            sessionRepository
                    .findById(sessionId)
                    .ifPresent(
                            s -> {
                                s.setBranch(branch);
                                sessionRepository.save(s);
                            });
        } catch (RuntimeException e) {
            log.error(
                    "Session {}: its work is on branch {} but that could not be saved: {}",
                    sessionId,
                    branch,
                    e.getMessage());
        }
    }

    /**
     * Submits run(...) to the internal thread pool if the session is not already active.
     *
     * @return {@code true} if the run was accepted, {@code false} if the session was already active
     *     or the executor rejected the task (overload).
     */
    public boolean runAsync(String sessionId, String inputContext) {
        synchronized (activeSessions) {
            if (!activeSessions.add(sessionId)) {
                log.info(
                        "WorkflowEngine: session {} is already active, ignoring duplicate runAsync",
                        sessionId);
                return false;
            }
            // Only a session that has not run yet may start; checked after the claim above, so two
            // concurrent requests cannot both pass it.
            boolean submitted = false;
            try {
                Optional<Session> current = sessionRepository.findById(sessionId);
                if (current.isEmpty() || current.get().getStatus() != SessionStatus.CREATED) {
                    log.info(
                            "WorkflowEngine: session {} is {}, not starting it again",
                            sessionId,
                            current.map(s -> s.getStatus().toString()).orElse("deleted"));
                    return false;
                }
                executor.submit(
                        () -> {
                            runs.start(sessionId);
                            try {
                                run(sessionId, inputContext);
                            } finally {
                                runs.end(sessionId);
                                activeSessions.remove(sessionId);
                            }
                        });
                submitted = true;
                return true;
            } catch (RejectedExecutionException ree) {
                log.warn("WorkflowEngine: executor overloaded, rejecting session {}", sessionId);
                return false;
            } finally {
                if (!submitted) {
                    activeSessions.remove(sessionId);
                }
            }
        }
    }

    /**
     * Executes the deletion of a workspace while preventing new runs from being admitted for it.
     * Returns {@code false} if any session in the workspace is currently active or running.
     */
    public boolean tryDeleteWorkspace(String workspaceId, Runnable deleteAction) {
        return tryDelete(() -> sessionRepository.findByWorkspaceId(workspaceId), deleteAction);
    }

    /** Like {@link #tryDeleteWorkspace}, for the sessions of one workflow. */
    public boolean tryDeleteWorkflow(String workflowId, Runnable deleteAction) {
        return tryDelete(() -> sessionRepository.findByWorkflowId(workflowId), deleteAction);
    }

    /** Like {@link #tryDeleteWorkspace}, for a single session. */
    public boolean tryDeleteSession(String sessionId, Runnable deleteAction) {
        return tryDelete(
                () -> sessionRepository.findById(sessionId).stream().toList(), deleteAction);
    }

    /**
     * Creates a new session for {@code workflowDefinitionId} inside {@code workspaceId}, serialized
     * against workflow and workspace deletion. Returns empty if the workflow does not exist.
     */
    public Optional<Session> createSession(String workspaceId, String workflowDefinitionId) {
        synchronized (activeSessions) {
            if (workflowRepository.findById(workflowDefinitionId).isEmpty()) {
                return Optional.empty();
            }
            Session session = new Session();
            session.setWorkspaceId(workspaceId);
            session.setWorkflowDefinitionId(workflowDefinitionId);
            session.setStatus(SessionStatus.CREATED);
            session.setStartedAt(System.currentTimeMillis());
            sessionRepository.saveNew(session);
            return Optional.of(session);
        }
    }

    private boolean tryDelete(Supplier<List<Session>> sessions, Runnable deleteAction) {
        synchronized (activeSessions) {
            boolean running =
                    sessions.get().stream()
                            .anyMatch(
                                    s ->
                                            s.getStatus() == SessionStatus.RUNNING
                                                    || isActive(s.getId()));
            if (running) {
                return false;
            }
            deleteAction.run();
            return true;
        }
    }

    /**
     * Cancels a running session: the node in flight is aborted and nothing further is started. The
     * session then ends FAILED with {@code error: "cancelled"}.
     *
     * @return {@code true} if the session was running and cancellation was requested; {@code false}
     *     if it is not running (including still waiting for a free thread)
     */
    public boolean cancel(String sessionId) {
        return runs.cancel(sessionId);
    }

    /** Returns true if the session is currently executing. */
    public boolean isActive(String sessionId) {
        return activeSessions.contains(sessionId);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /**
     * Transitions the session to FAILED status, sets {@code completedAt}, persists it, and
     * broadcasts {@link com.loom.event.EventType#SESSION_FAILED}.
     */
    private void failSession(Session session, String reason) {
        session.setStatus(SessionStatus.FAILED);
        session.setCompletedAt(System.currentTimeMillis());
        sessionRepository.save(session);
        broadcast(session.getId(), EventType.SESSION_FAILED, Map.of("error", reason));
    }

    /**
     * Broadcasts a {@link WorkflowEvent} to all connected SSE clients. Exceptions are swallowed and
     * logged so that broadcast failures never interrupt session execution.
     */
    private void broadcast(String sessionId, EventType type, Map<String, Object> data) {
        try {
            WorkflowEvent event =
                    WorkflowEvent.builder()
                            .eventType(type)
                            .sessionId(sessionId)
                            .data(mapper.valueToTree(data))
                            .build();
            sseManager.broadcast(event);
        } catch (Exception e) {
            log.error("Failed to broadcast {} for session={}", type, sessionId, e);
        }
    }

    /**
     * Returns the effective node timeout in seconds. Prefers {@link #nodeTimeoutOverride} when
     * positive, then {@link LoomEnv#LOOM_NODE_TIMEOUT_SECONDS}.
     */
    long nodeTimeoutSeconds() {
        if (nodeTimeoutOverride > 0) return nodeTimeoutOverride;
        return LoomEnv.LOOM_NODE_TIMEOUT_SECONDS.getLong();
    }
}
