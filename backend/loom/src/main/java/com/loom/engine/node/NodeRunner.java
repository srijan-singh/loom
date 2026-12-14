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
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.AgentExecutionStatus;
import com.loom.domain.WorkflowNode;
import com.loom.engine.StateManager;
import com.loom.engine.agent.AgentBackend;
import com.loom.engine.agent.AgentRuntime;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;
import com.loom.transport.SSEManager;

@Slf4j
public class NodeRunner {
    private final AgentRuntime agentRuntime;
    private final StateManager stateManager;
    private final ExecutorService executorService;
    private final SSEManager sseManager;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Optional AgentBackend used for abort-on-timeout. When set, a timeout triggers {@link
     * AgentBackend#abort} on the backend session id tracked for each running node.
     */
    private final AgentBackend agentBackend;

    /**
     * Maps "{sessionId}::{nodeId}" → backend session id while a node is running, so the timeout
     * handler can call {@link AgentBackend#abort}.
     */
    private final ConcurrentHashMap<String, String> activeBackendSessions =
            new ConcurrentHashMap<>();

    /**
     * Constructs a NodeRunner without AgentBackend integration (backward-compatible constructor).
     * Abort-on-timeout falls back to {@link Future#cancel}.
     */
    public NodeRunner(
            AgentRuntime agentRuntime,
            StateManager stateManager,
            ExecutorService executorService,
            SSEManager sseManager) {
        this(agentRuntime, stateManager, executorService, sseManager, null);
    }

    /**
     * Constructs a NodeRunner with AgentBackend integration. When a timeout occurs the backend
     * session is aborted via {@link AgentBackend#abort} in addition to cancelling the future.
     */
    public NodeRunner(
            AgentRuntime agentRuntime,
            StateManager stateManager,
            ExecutorService executorService,
            SSEManager sseManager,
            AgentBackend agentBackend) {
        this.agentRuntime = agentRuntime;
        this.stateManager = stateManager;
        this.executorService = executorService;
        this.sseManager = sseManager;
        this.agentBackend = agentBackend;
    }

    /**
     * Registers a backend session id for abort-on-timeout. Called by the execution task before
     * delegating to the agent runtime so that the timeout handler has an id to abort.
     *
     * @param sessionId the Loom session id
     * @param nodeId the workflow node id
     * @param backendSessionId the opaque id returned by {@link AgentBackend#createSession}
     */
    public void registerBackendSession(String sessionId, String nodeId, String backendSessionId) {
        activeBackendSessions.put(sessionId + "::" + nodeId, backendSessionId);
    }

    /** Removes the backend session registration when a node finishes (success or failure). */
    public void unregisterBackendSession(String sessionId, String nodeId) {
        activeBackendSessions.remove(sessionId + "::" + nodeId);
    }

    /**
     * TODO
     *
     * @param sessionId
     * @param node
     * @param ctx
     * @param timeoutSeconds
     * @return
     */
    public NodeResult run(String sessionId, WorkflowNode node, String ctx, long timeoutSeconds) {
        stateManager.setStatus(sessionId, node.getId(), QUEUED);
        broadcast(sessionId, NODE_QUEUED, Map.of("nodeId", node.getId()));
        // prepare task
        Callable<String> nodeTask =
                () -> {
                    stateManager.setStatus(sessionId, node.getId(), RUNNING);
                    broadcast(sessionId, NODE_RUNNING, Map.of("nodeId", node.getId()));
                    return agentRuntime.executeNode(sessionId, node, ctx);
                };
        // run task
        Future<String> future = null;
        try {
            future = executorService.submit(nodeTask);
            String output = future.get(timeoutSeconds, TimeUnit.SECONDS);
            stateManager.setStatus(sessionId, node.getId(), AgentExecutionStatus.COMPLETED);
            broadcast(sessionId, EventType.NODE_COMPLETED, Map.of("nodeId", node.getId()));
            return new NodeResult(COMPLETED, output);
        } catch (TimeoutException te) {
            // Abort the backend session before cancelling the future so the backend
            // has a chance to clean up before the thread is interrupted.
            abortBackendSession(sessionId, node.getId());
            if (future != null) {
                future.cancel(true);
            }
            stateManager.setStatus(sessionId, node.getId(), AgentExecutionStatus.TIMED_OUT);
            broadcast(
                    sessionId,
                    EventType.NODE_FAILED,
                    Map.of("nodeId", node.getId(), "reason", "timeout"));
            return new NodeResult(TIMED_OUT, null);
        } catch (InterruptedException ie) {
            abortBackendSession(sessionId, node.getId());
            if (future != null) {
                future.cancel(true);
            }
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

    /**
     * Calls {@link AgentBackend#abort} for the backend session currently registered for this node,
     * if an {@link AgentBackend} is wired and a session id is registered. Never throws.
     */
    private void abortBackendSession(String sessionId, String nodeId) {
        if (agentBackend == null) return;
        String backendSessionId = activeBackendSessions.remove(sessionId + "::" + nodeId);
        if (backendSessionId != null) {
            try {
                agentBackend.abort(backendSessionId);
            } catch (Exception e) {
                log.warn(
                        "AgentBackend.abort threw for backendSession={} session={} node={}: {}",
                        backendSessionId,
                        sessionId,
                        nodeId,
                        e.getMessage());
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
