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
package com.loom.engine.node;

import static com.loom.domain.AgentExecutionStatus.COMPLETED;
import static com.loom.domain.AgentExecutionStatus.FAILED;
import static com.loom.domain.AgentExecutionStatus.QUEUED;
import static com.loom.domain.AgentExecutionStatus.RUNNING;
import static com.loom.domain.AgentExecutionStatus.TIMED_OUT;
import static com.loom.event.EventType.NODE_QUEUED;
import static com.loom.event.EventType.NODE_RUNNING;

import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.AgentExecutionStatus;
import com.loom.domain.WorkflowNode;
import com.loom.engine.SessionWorkspaces;
import com.loom.engine.StateManager;
import com.loom.engine.agent.AgentNodeExecutor;
import com.loom.engine.agent.ApprovalLevel;
import com.loom.engine.agent.NodeBrief;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;
import com.loom.transport.SSEManager;

@Slf4j
public class NodeRunner {
    /** How long a timed-out worker may take to save and remove its worktree. */
    private static final long SETTLE_SECONDS = 30;

    /** How often the node's time budget is re-checked while it runs. */
    private static final long POLL_MILLIS = 100;

    private final AgentNodeExecutor nodeExecutor;
    private final StateManager stateManager;
    private final ExecutorService executorService;
    private final SSEManager sseManager;
    private final ObjectMapper mapper = new ObjectMapper();

    public NodeRunner(
            AgentNodeExecutor nodeExecutor,
            StateManager stateManager,
            ExecutorService executorService,
            SSEManager sseManager) {
        this.nodeExecutor = nodeExecutor;
        this.stateManager = stateManager;
        this.executorService = executorService;
        this.sseManager = sseManager;
    }

    /**
     * Runs one node on the node executor pool: QUEUED → RUNNING → COMPLETED / FAILED / TIMED_OUT,
     * broadcasting the matching SSE events. On timeout or interruption the backend session is
     * aborted before the future is cancelled, so the backend can clean up.
     *
     * @param sessionId the Loom session id
     * @param node the node to run
     * @param ctx the input context for the node
     * @param timeoutSeconds how long the node may actively run before it is timed out; time spent
     *     queued or waiting for the user to answer a permission request does not count
     * @return the node's terminal status and output
     */
    public NodeResult run(String sessionId, WorkflowNode node, String ctx, long timeoutSeconds) {
        return run(sessionId, node, ctx, timeoutSeconds, false);
    }

    /**
     * Same as {@link #run(String, WorkflowNode, String, long)}; when {@code isolated} the node gets
     * its own working directory (see {@link AgentNodeExecutor#executeNode(String, WorkflowNode,
     * String, boolean)}) because it runs in parallel with sibling nodes.
     */
    public NodeResult run(
            String sessionId,
            WorkflowNode node,
            String ctx,
            long timeoutSeconds,
            boolean isolated) {
        return run(sessionId, node, ctx, timeoutSeconds, isolated, NodeBrief.NONE);
    }

    /** Same as above, with what the executor adds to the node's run (see {@link NodeBrief}). */
    public NodeResult run(
            String sessionId,
            WorkflowNode node,
            String ctx,
            long timeoutSeconds,
            boolean isolated,
            NodeBrief brief) {
        stateManager.setStatus(sessionId, node.getId(), QUEUED);
        broadcast(sessionId, NODE_QUEUED, Map.of("nodeId", node.getId()));
        // prepare task
        AtomicBoolean started = new AtomicBoolean();
        Callable<String> nodeTask =
                () -> {
                    started.set(true);
                    stateManager.setStatus(sessionId, node.getId(), RUNNING);
                    broadcast(sessionId, NODE_RUNNING, Map.of("nodeId", node.getId()));
                    return nodeExecutor.executeNode(sessionId, node, ctx, isolated, brief);
                };
        // run task
        Future<String> future = null;
        try {
            future = executorService.submit(nodeTask);
            String output;
            try {
                output = awaitWithinBudget(future, started, sessionId, node, timeoutSeconds);
            } catch (TimeoutException te) {
                if (nodeExecutor.abortNode(sessionId, node.getId())) {
                    throw te;
                }
                // The worker had already claimed its result: that is the node's outcome, so
                // the timeout and a published report can never both take effect.
                output = future.get(SETTLE_SECONDS, TimeUnit.SECONDS);
            }
            stateManager.setStatus(sessionId, node.getId(), AgentExecutionStatus.COMPLETED);
            broadcast(sessionId, EventType.NODE_COMPLETED, Map.of("nodeId", node.getId()));
            return new NodeResult(COMPLETED, output);
        } catch (TimeoutException te) {
            // Abort the backend session before cancelling the future so the backend
            // has a chance to clean up before the thread is interrupted.
            nodeExecutor.abortNode(sessionId, node.getId());
            if (future != null) {
                future.cancel(true);
            }
            // The worker saves and removes its worktree first; only then is TIMED_OUT true to
            // record (a restart before this point still finds the execution RUNNING).
            nodeExecutor.awaitSettled(sessionId, node.getId(), SETTLE_SECONDS);
            stateManager.setStatus(sessionId, node.getId(), AgentExecutionStatus.TIMED_OUT);
            broadcast(
                    sessionId,
                    EventType.NODE_FAILED,
                    Map.of("nodeId", node.getId(), "reason", "timeout"));
            return new NodeResult(TIMED_OUT, null);
        } catch (InterruptedException ie) {
            nodeExecutor.abortNode(sessionId, node.getId());
            if (future != null) {
                future.cancel(true);
            }
            // Let the worker save and remove its worktree before the session is wound up.
            nodeExecutor.awaitSettled(sessionId, node.getId(), SETTLE_SECONDS);
            Thread.currentThread().interrupt();
            stateManager.setStatus(sessionId, node.getId(), AgentExecutionStatus.FAILED);
            broadcast(
                    sessionId,
                    EventType.NODE_FAILED,
                    Map.of("nodeId", node.getId(), "reason", "cancelled"));
            return new NodeResult(FAILED, "cancelled");
        } catch (Exception e) {
            stateManager.setStatus(sessionId, node.getId(), AgentExecutionStatus.FAILED);
            Throwable target = e.getCause() != null ? e.getCause() : e;
            String reason =
                    target.getMessage() != null
                            ? target.getMessage()
                            : target.getClass().getSimpleName();
            broadcast(
                    sessionId,
                    EventType.NODE_FAILED,
                    Map.of("nodeId", node.getId(), "reason", reason));
            return new NodeResult(FAILED, target.getMessage());
        }
    }

    /** Whether the node is still running, e.g. a timed-out node that has not stopped. */
    public boolean isRunning(String sessionId, String nodeId) {
        return nodeExecutor.isRunning(sessionId, nodeId);
    }

    /** Sets what the session's agents may do without asking (see {@link ApprovalLevel}). */
    public void setAutoApprove(String sessionId, ApprovalLevel level) {
        nodeExecutor.setAutoApprove(sessionId, level);
    }

    /** Opens the session's own worktree (see {@link AgentNodeExecutor#beginSession}). */
    public void beginSession(String sessionId) {
        nodeExecutor.beginSession(sessionId);
    }

    /** Merges parallel nodes' work into the session's branch. */
    public SessionWorkspaces.MergeReport mergeWorkerWork(String sessionId, Set<String> completed) {
        return nodeExecutor.mergeWorkerWork(sessionId, completed);
    }

    /** Closes the session's worktree; returns the branch holding its work, if any. */
    public Optional<String> endSession(String sessionId) {
        return nodeExecutor.endSession(sessionId);
    }

    /**
     * Waits for the node's result, charging only time the node is actually working against its
     * budget: not while it is queued, and not while it waits for the user to answer a permission.
     */
    private String awaitWithinBudget(
            Future<String> future,
            AtomicBoolean started,
            String sessionId,
            WorkflowNode node,
            long timeoutSeconds)
            throws InterruptedException, ExecutionException, TimeoutException {
        long remainingNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds);
        long last = System.nanoTime();
        boolean wasWorking = false;
        while (true) {
            try {
                return future.get(POLL_MILLIS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException poll) {
                long now = System.nanoTime();
                boolean working =
                        started.get()
                                && !nodeExecutor.isAwaitingPermission(sessionId, node.getId());
                // Charge an interval only if the node was working at both of its ends, so a
                // permission wait that began or ended inside it is never billed.
                if (working && wasWorking) {
                    remainingNanos -= now - last;
                }
                wasWorking = working;
                last = now;
                if (remainingNanos <= 0) {
                    throw poll;
                }
            }
        }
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
}
