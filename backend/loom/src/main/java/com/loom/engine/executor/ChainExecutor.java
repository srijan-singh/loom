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
package com.loom.engine.executor;

import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.AgentExecutionStatus;
import com.loom.domain.EdgeCondition;
import com.loom.domain.NodeType;
import com.loom.domain.Session;
import com.loom.domain.SessionStatus;
import com.loom.domain.WorkflowEdge;
import com.loom.domain.WorkflowNode;
import com.loom.engine.SessionRuns;
import com.loom.engine.StateManager;
import com.loom.engine.agent.NodeBrief;
import com.loom.engine.graph.ExecutionPlan;
import com.loom.engine.node.NodeResult;
import com.loom.engine.node.NodeRunner;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;
import com.loom.storage.repository.SessionRepository;
import com.loom.transport.SSEManager;

@Slf4j
public class ChainExecutor {

    private static final int MAX_JOINED_CHARS = 200_000;

    private final StateManager stateManager;
    private final NodeRunner nodeRunner;
    private final SessionRepository sessionRepository;
    private final SSEManager sseManager;
    private final SessionRuns runs;
    private final ObjectMapper mapper = new ObjectMapper();

    public ChainExecutor(
            StateManager stateManager,
            NodeRunner nodeRunner,
            SessionRepository sessionRepository,
            SSEManager sseManager,
            SessionRuns runs) {
        this.stateManager = stateManager;
        this.nodeRunner = nodeRunner;
        this.sessionRepository = sessionRepository;
        this.sseManager = sseManager;
        this.runs = runs;
    }

    public void run(
            @NonNull Session session,
            @NonNull ExecutionPlan plan,
            @NonNull String inputContext,
            long timeoutSeconds) {
        String sessionId = session.getId();

        // Set status to running
        session.setStatus(SessionStatus.RUNNING);
        sessionRepository.save(session);

        // Initialize all nodes as pending
        plan.getOrderedNodes()
                .forEach(
                        node ->
                                stateManager.setStatus(
                                        sessionId, node.getId(), AgentExecutionStatus.PENDING));

        // Broadcast session as started
        broadcast(sessionId, EventType.SESSION_STARTED, Map.of());

        // The session works on a branch of its own, never in the user's checkout.
        try {
            nodeRunner.beginSession(sessionId);
        } catch (IllegalStateException e) {
            session.setStatus(SessionStatus.FAILED);
            session.setCompletedAt(System.currentTimeMillis());
            sessionRepository.save(session);
            broadcast(sessionId, EventType.SESSION_FAILED, Map.of("error", e.getMessage()));
            return;
        }

        // Track context and activation. A node reached from several predecessors (a join) gets
        // all their outputs, not just the last one.
        Map<String, Map<String, String>> nodeInputs = new HashMap<>();
        WorkflowNode startNode = plan.getOrderedNodes().get(0);
        addInput(nodeInputs, startNode.getId(), startNode, inputContext);

        Set<String> activatedNodes = new HashSet<>();
        activatedNodes.add(startNode.getId());

        // Execute nodes in topological order
        for (WorkflowNode node : plan.getOrderedNodes()) {
            if (Thread.currentThread().isInterrupted()) {
                break; // cancelled: start nothing further
            }
            NodeType nodeType = node.getNodeType();
            final String nodeId = node.getId();

            if (NodeType.START.equals(nodeType)) {
                stateManager.setStatus(sessionId, nodeId, AgentExecutionStatus.COMPLETED);
                broadcast(sessionId, EventType.NODE_COMPLETED, Map.of("nodeId", nodeId));
                List<WorkflowNode> nextNodes =
                        stateManager.resolveNextNodes(
                                sessionId, nodeId, plan, AgentExecutionStatus.COMPLETED);
                for (WorkflowNode nextNode : nextNodes) {
                    activatedNodes.add(nextNode.getId());
                    addInput(nodeInputs, nextNode.getId(), node, inputContext);
                }
                propagateWaiting(sessionId, nodeId, plan, AgentExecutionStatus.COMPLETED);
                continue;
            }

            if (NodeType.END.equals(nodeType)) {
                if (!activatedNodes.contains(nodeId)) {
                    continue;
                }
                stateManager.setStatus(sessionId, nodeId, AgentExecutionStatus.COMPLETED);
                broadcast(sessionId, EventType.NODE_COMPLETED, Map.of("nodeId", nodeId));
                continue;
            }

            // WORKER node - skip if not activated
            if (!activatedNodes.contains(nodeId)) {
                continue;
            }

            String ctx = joinInputs(nodeInputs.get(nodeId), inputContext);

            // Delegate single-node execution to NodeRunner
            NodeResult result =
                    nodeRunner.run(
                            sessionId, node, ctx, timeoutSeconds, false, briefFor(plan, node));

            // A timed-out node that has not stopped may still be writing to the session's
            // checkout: no successor may start on, or read, a state it is still changing.
            if (AgentExecutionStatus.TIMED_OUT.equals(result.status())
                    && nodeRunner.isRunning(sessionId, nodeId)) {
                log.error(
                        "Session {}: node {} timed out but is still running; no further node starts",
                        sessionId,
                        nodeId);
                break;
            }

            List<WorkflowNode> nextNodes =
                    stateManager.resolveNextNodes(sessionId, nodeId, plan, result.status());

            for (WorkflowNode nextNode : nextNodes) {
                activatedNodes.add(nextNode.getId());
                addInput(
                        nodeInputs,
                        nextNode.getId(),
                        node,
                        result.isSuccess() && result.output() != null ? result.output() : ctx);
            }
            propagateWaiting(sessionId, nodeId, plan, result.status());
        }

        // The outcome is decided here: a cancel accepted before this point is reflected in it, one
        // after it is refused. Also clears the interrupt flag for the final writes below.
        boolean cancelled = runs.settle(sessionId);
        Optional<String> branch = nodeRunner.endSession(sessionId);

        // Compute terminal status
        long completedCount =
                plan.getOrderedNodes().stream()
                        .filter(
                                node ->
                                        !NodeType.START.equals(node.getNodeType())
                                                && !NodeType.END.equals(node.getNodeType()))
                        .filter(
                                node ->
                                        AgentExecutionStatus.COMPLETED.equals(
                                                stateManager.getStatus(sessionId, node.getId())))
                        .count();

        long failedCount =
                plan.getOrderedNodes().stream()
                        .filter(
                                node ->
                                        !NodeType.START.equals(node.getNodeType())
                                                && !NodeType.END.equals(node.getNodeType()))
                        .filter(
                                node -> {
                                    AgentExecutionStatus status =
                                            stateManager.getStatus(sessionId, node.getId());
                                    return AgentExecutionStatus.FAILED.equals(status)
                                            || AgentExecutionStatus.TIMED_OUT.equals(status);
                                })
                        .count();

        SessionStatus terminalStatus;
        if (cancelled) {
            terminalStatus = SessionStatus.FAILED;
        } else if (failedCount == 0) {
            terminalStatus = SessionStatus.COMPLETED;
        } else if (completedCount == 0) {
            terminalStatus = SessionStatus.FAILED;
        } else {
            terminalStatus = SessionStatus.PARTIAL;
        }

        session.setStatus(terminalStatus);
        session.setCompletedAt(System.currentTimeMillis());
        session.setBranch(branch.orElse(null));
        sessionRepository.save(session);

        EventType terminalEvent =
                (SessionStatus.COMPLETED.equals(terminalStatus))
                        ? EventType.SESSION_COMPLETED
                        : EventType.SESSION_FAILED;

        Map<String, Object> terminalData = new HashMap<>();
        if (cancelled) {
            terminalData.put("error", "cancelled");
        }
        branch.ifPresent(b -> terminalData.put("branch", b));
        broadcast(sessionId, terminalEvent, terminalData);
    }

    /**
     * Tells the node what the edges around it agree on: the format it gets its input in, and the
     * format its successors expect from it. If such an edge is set to verify, the node checks its
     * result against that format before its session ends.
     */
    static NodeBrief briefFor(ExecutionPlan plan, WorkflowNode node) {
        List<String> notes = new ArrayList<>();
        List<String> checks = new ArrayList<>();
        for (WorkflowNode from : plan.getOrderedNodes()) {
            for (WorkflowEdge e : plan.getOutgoingEdges(from.getId())) {
                if (node.getId().equals(e.getToNodeId()) && hasContract(e)) {
                    notes.add(
                            "Your input comes from \"%s\" in this format:\n%s"
                                    .formatted(nameOf(from), e.getContract().strip()));
                }
            }
        }
        for (WorkflowEdge e : plan.getOutgoingEdges(node.getId())) {
            if (!hasContract(e)) {
                continue;
            }
            String to = nameOf(plan.getNode(e.getToNodeId()));
            String format = e.getContract().strip();
            notes.add(
                    "Your result goes to \"%s\", which expects it in this format:\n%s"
                            .formatted(to, format));
            // An ON_FAILURE edge is followed only when this node failed, so there is no result to
            // check.
            if (e.isVerifyContract() && e.getCondition() != EdgeCondition.ON_FAILURE) {
                checks.add("\"%s\" expects:\n%s".formatted(to, format));
            }
        }
        String note = notes.isEmpty() ? null : "## Hand-over\n" + String.join("\n\n", notes);
        String verify =
                checks.isEmpty()
                        ? null
                        : ("Before your result is handed over, check that it is in the format"
                                + " the next agent expects. Check the format only: whether"
                                + " the content is right or wrong does not matter, and you"
                                + " must not change it. If the format is not followed, put"
                                + " the same content into it. Reply with the final result"
                                + " and nothing else.\n\n"
                                + String.join("\n\n", checks));
        return new NodeBrief(note, verify, null);
    }

    private static boolean hasContract(WorkflowEdge e) {
        return e.getContract() != null && !e.getContract().isBlank();
    }

    private static String nameOf(WorkflowNode n) {
        return n.getLabel() != null && !n.getLabel().isBlank() ? n.getLabel() : n.getId();
    }

    private static void addInput(
            Map<String, Map<String, String>> nodeInputs,
            String toNodeId,
            WorkflowNode from,
            String text) {
        String name =
                from.getLabel() != null && !from.getLabel().isBlank()
                        ? from.getLabel() + " (" + from.getId() + ")"
                        : from.getId();
        nodeInputs.computeIfAbsent(toNodeId, id -> new LinkedHashMap<>()).put(name, text);
    }

    /**
     * One predecessor's output is passed on as is; several are labelled by their node. A join of
     * more than {@link #MAX_JOINED_CHARS} gives each predecessor an equal share, so context that
     * several branches inherit from a common ancestor cannot multiply along the graph.
     */
    private static String joinInputs(Map<String, String> inputs, String fallback) {
        if (inputs == null || inputs.isEmpty()) {
            return fallback;
        }
        if (inputs.size() == 1) {
            return inputs.values().iterator().next();
        }
        long total = 0;
        for (String text : inputs.values()) {
            total += text.length();
        }
        int share = total > MAX_JOINED_CHARS ? MAX_JOINED_CHARS / inputs.size() : Integer.MAX_VALUE;
        StringBuilder sb = new StringBuilder();
        inputs.forEach(
                (from, text) -> {
                    sb.append("## Output of ").append(from).append("\n");
                    if (text.length() > share) {
                        sb.append(text, 0, share).append("\n[truncated]");
                    } else {
                        sb.append(text);
                    }
                    sb.append("\n\n");
                });
        return sb.toString().strip();
    }

    private void propagateWaiting(
            String sessionId, String nodeId, ExecutionPlan plan, AgentExecutionStatus status) {
        List<WorkflowNode> waiting = stateManager.resolveNextNodes(sessionId, nodeId, plan, status);
        for (WorkflowNode w : waiting) {
            broadcast(sessionId, EventType.NODE_WAITING, Map.of("nodeId", w.getId()));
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
