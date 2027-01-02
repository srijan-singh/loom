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

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.AgentExecutionStatus;
import com.loom.domain.NodeType;
import com.loom.domain.Session;
import com.loom.domain.SessionStatus;
import com.loom.domain.WorkflowNode;
import com.loom.domain.WorkspaceKnowledge;
import com.loom.engine.SessionRuns;
import com.loom.engine.StateManager;
import com.loom.engine.agent.NodeBrief;
import com.loom.engine.graph.SupervisorCharter;
import com.loom.engine.graph.SupervisorExecutionPlan;
import com.loom.engine.graph.SupervisorResponse;
import com.loom.engine.node.NodeResult;
import com.loom.engine.node.NodeRunner;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;
import com.loom.storage.repository.SessionMessageRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import com.loom.transport.SSEManager;

@Slf4j
public class SupervisorExecutor {

    /**
     * How long a cancelled batch may take to wind down; a worker saves and removes its worktree.
     */
    private static final long SETTLE_SECONDS = 35;

    /** A dispatched worker: its future, and whether it started and has ended. */
    private record Worker(Future<?> future, AtomicBoolean started, CountDownLatch ended) {}

    private final StateManager stateManager;
    private final NodeRunner nodeRunner;
    private final ExecutorService workerExecutor;
    private final WorkspaceKnowledgeRepository knowledgeRepository;
    private final SessionRepository sessionRepository;
    private final SSEManager sseManager;
    private final SessionRuns runs;
    private final SupervisorDesk desk;
    private final ObjectMapper mapper = new ObjectMapper();

    public SupervisorExecutor(
            StateManager stateManager,
            NodeRunner nodeRunner,
            ExecutorService workerExecutor,
            WorkspaceKnowledgeRepository knowledgeRepository,
            SessionRepository sessionRepository,
            SSEManager sseManager,
            SessionRuns runs,
            SessionMessageRepository messages) {
        this.stateManager = stateManager;
        this.nodeRunner = nodeRunner;
        this.workerExecutor = workerExecutor;
        this.knowledgeRepository = knowledgeRepository;
        this.sessionRepository = sessionRepository;
        this.sseManager = sseManager;
        this.runs = runs;
        this.desk = new SupervisorDesk(messages, sseManager);
    }

    /** Where the user talks to a running supervisor. */
    public SupervisorDesk desk() {
        return desk;
    }

    public void run(
            Session session,
            SupervisorExecutionPlan plan,
            String inputContext,
            long timeoutSeconds,
            SupervisorCharter charter) {

        String sessionId = session.getId();
        WorkflowNode supervisorNode = plan.getSupervisorNode();

        // Build the permitted worker ID set once - only these may be dispatched
        Set<String> permittedWorkerIds = new HashSet<>();
        plan.getWorkerNodes().forEach(workerNode -> permittedWorkerIds.add(workerNode.getId()));

        // Set session to Running
        session.setStatus(SessionStatus.RUNNING);
        sessionRepository.save(session);

        // Initialize all nodes are PENDING (supervisor + worker)
        plan.getOrderedNodes()
                .forEach(
                        node ->
                                stateManager.setStatus(
                                        sessionId, node.getId(), AgentExecutionStatus.PENDING));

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

        desk.begin(sessionId); // the engine ends it, whichever way the run stops
        List<WorkspaceKnowledge> workerReports = Collections.EMPTY_LIST;
        int iteration = 0;
        boolean done = false;
        boolean parseFailed = false;
        boolean anyWorkersFailed = false;
        String mergeNotes = "";

        while (iteration < plan.getMaxIterations()
                && !done
                && !Thread.currentThread().isInterrupted()) {
            // --- SUPERVISOR TURN ---
            List<String> userNotes = desk.takeNotes(sessionId);
            String supervisorCtx =
                    buildSupervisorContext(
                            inputContext,
                            workerReports,
                            iteration,
                            plan.getWorkerNodes(),
                            mergeNotes,
                            charter,
                            userNotes);
            NodeResult supResult =
                    nodeRunner.run(sessionId, supervisorNode, supervisorCtx, timeoutSeconds);

            if (!AgentExecutionStatus.COMPLETED.equals(supResult.status())) {
                parseFailed = true;
                break;
            }

            String superVisorOutput = supResult.output();
            Optional<SupervisorResponse> parsedOpt = parseSupervisorResponse(superVisorOutput);

            if (parsedOpt.isEmpty()) {
                log.warn("Failed to parse supervisor response for sessionId={}", sessionId);
                parseFailed = true;
                break;
            }

            SupervisorResponse supervisorResponse = parsedOpt.get();
            if (charter.reviewDecisions()) {
                try {
                    supervisorResponse =
                            desk.review(sessionId, supervisorNode.getId(), supervisorResponse)
                                    .orElse(supervisorResponse);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); // cancelled while the user was deciding
                    break;
                }
            }
            desk.post(
                    sessionId,
                    supervisorNode.getId(),
                    supervisorResponse.isDone()
                            ? "user"
                            : String.valueOf(supervisorResponse.getDispatchTo()),
                    "decision",
                    SupervisorDesk.describe(supervisorResponse));
            if (supervisorResponse.isDone()) {
                if (desk.hasNotes(sessionId)) {
                    // The user spoke while this turn ran: give the supervisor a turn to read it.
                    if (iteration + 1 < plan.getMaxIterations()) {
                        iteration++;
                        continue;
                    }
                    desk.post(
                            sessionId,
                            supervisorNode.getId(),
                            "user",
                            "note",
                            "Your last note came too late and was not delivered.");
                }
                done = true;
                break;
            }

            // --- WORKER DISPATCH BATCH ---
            List<String> rawDispatch =
                    supervisorResponse.getDispatchTo() != null
                            ? supervisorResponse.getDispatchTo()
                            : List.of();

            List<String> toDispatch = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String id : rawDispatch) {
                // Deduplicate
                if (!seen.add(id)) {
                    continue;
                }
                WorkflowNode candidate = plan.getNode(id);
                if (candidate == null) {
                    log.warn("runSupervisor: dispatcher returned unknown nodeId={}, skipping", id);
                    continue;
                }
                if (!NodeType.WORKER.equals(candidate.getNodeType())
                        || !permittedWorkerIds.contains(id)) {
                    log.warn(
                            "runSupervisor: nodeId={} is not a permitted WORKER node, skipping",
                            id);
                    continue;
                }
                toDispatch.add(id);
            }

            // Submit each worker and wait for the batch to complete.
            boolean[] workerFailed = {false};
            List<Worker> workers =
                    dispatchWorkerBatch(
                            sessionId,
                            toDispatch,
                            plan,
                            buildWorkerContext(
                                    inputContext,
                                    supervisorResponse.getMessage(),
                                    charter,
                                    userNotes),
                            timeoutSeconds,
                            workerFailed,
                            workerBrief(charter));
            anyWorkersFailed |= joinWorkerBatch(sessionId, workers);

            if (workerFailed[0]) {
                anyWorkersFailed = true;
            }

            // Bring the workers' file changes together in the session's branch, so the next
            // batch builds on them.
            if (!Thread.currentThread().isInterrupted()) {
                Set<String> completed = new HashSet<>();
                for (String id : toDispatch) {
                    if (AgentExecutionStatus.COMPLETED.equals(
                            stateManager.getStatus(sessionId, id))) {
                        completed.add(id);
                    }
                }
                mergeNotes = nodeRunner.mergeWorkerWork(sessionId, completed).describe();
                if (mergeNotes.contains("NOT merged")) {
                    anyWorkersFailed = true;
                }
            }

            workerReports =
                    knowledgeRepository != null
                            ? knowledgeRepository.findBySessionId(sessionId)
                            : Collections.EMPTY_LIST;

            broadcast(
                    sessionId,
                    EventType.WORKFLOW_STATE_CHANGE,
                    Map.of("iteration", iteration, "dispatchedTo", toDispatch));

            iteration++;
        }

        // --- COMPUTE TERMINAL STATUS ---
        // The outcome is decided here: a cancel accepted before this point is reflected in it, one
        // after it is refused. Also clears the interrupt flag for the final writes below.
        boolean cancelled = runs.settle(sessionId);
        Optional<String> branch = nodeRunner.endSession(sessionId);
        SessionStatus terminalStatus;
        if (cancelled) {
            terminalStatus = SessionStatus.FAILED;
        } else if (done && !anyWorkersFailed && !parseFailed) {
            terminalStatus = SessionStatus.COMPLETED;
        } else if (parseFailed || iteration >= plan.getMaxIterations()) {
            terminalStatus = SessionStatus.PARTIAL;
        } else if (anyWorkersFailed) {
            terminalStatus = SessionStatus.PARTIAL;
        } else {
            terminalStatus = SessionStatus.COMPLETED;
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

    private List<Worker> dispatchWorkerBatch(
            String sessionId,
            List<String> toDispatch,
            SupervisorExecutionPlan plan,
            String inputContext,
            long timeoutSeconds,
            boolean[] workerFailedRef,
            NodeBrief brief) {
        List<Worker> workers = new ArrayList<>();
        for (String nodeId : toDispatch) {
            WorkflowNode workerNode = plan.getNode(nodeId);
            AtomicBoolean started = new AtomicBoolean();
            CountDownLatch ended = new CountDownLatch(1);
            Runnable task =
                    () -> {
                        started.set(true);
                        try {
                            NodeResult r =
                                    nodeRunner.run(
                                            sessionId,
                                            workerNode,
                                            inputContext,
                                            timeoutSeconds,
                                            true,
                                            brief);
                            if (r.status() != AgentExecutionStatus.COMPLETED) {
                                workerFailedRef[0] = true;
                            }
                            desk.post(
                                    sessionId,
                                    nodeId,
                                    plan.getSupervisorNode().getId(),
                                    "answer",
                                    answerText(r));
                        } finally {
                            ended.countDown();
                        }
                    };
            try {
                workers.add(new Worker(workerExecutor.submit(task), started, ended));
            } catch (RejectedExecutionException ree) {
                log.warn(
                        "runSupervisor: workerExecutor rejected node '{}' in session {}",
                        nodeId,
                        sessionId);
                stateManager.setStatus(sessionId, workerNode.getId(), AgentExecutionStatus.FAILED);
                broadcast(
                        sessionId,
                        EventType.NODE_FAILED,
                        Map.of("nodeId", workerNode.getId(), "reason", "rejected"));
                workerFailedRef[0] = true;
            }
        }
        return workers;
    }

    /**
     * Waits for every worker of the batch. Each worker is already bounded by its own node timeout
     * (which excludes queueing and permission waits), so the batch itself has no deadline.
     *
     * @return {@code true} when any worker failed or the wait was interrupted
     */
    private boolean joinWorkerBatch(String sessionId, List<Worker> workers) {
        boolean failed = false;
        for (Worker worker : workers) {
            try {
                worker.future().get();
            } catch (InterruptedException e) {
                workers.forEach(w -> w.future().cancel(true));
                awaitEnded(workers);
                Thread.currentThread().interrupt();
                return true;
            } catch (ExecutionException e) {
                log.warn("runSupervisor: worker failed for session {}", sessionId, e.getCause());
                failed = true;
            }
        }
        return failed;
    }

    /**
     * Waits for the workers that had started to finish winding down. Cancelling a future does not
     * wait for its task, and the session's workspace must not be removed while a worker is still
     * writing to it.
     */
    private static void awaitEnded(List<Worker> workers) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SETTLE_SECONDS);
        try {
            for (Worker worker : workers) {
                if (worker.started().get()) {
                    worker.ended().await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                }
            }
        } catch (InterruptedException e) {
            // gave up waiting; the caller restores the interrupt
        }
    }

    private Optional<SupervisorResponse> parseSupervisorResponse(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return Optional.empty();
        }
        try {
            SupervisorResponse resp = mapper.readValue(rawOutput.trim(), SupervisorResponse.class);
            return Optional.of(resp);
        } catch (Exception ignored) {
            // not pure JSON — fall through to extraction
        }
        SupervisorResponse last = null;
        try (JsonParser jp = mapper.createParser(rawOutput)) {
            JsonToken token;
            while ((token = jp.nextToken()) != null) {
                if (JsonToken.START_OBJECT.equals(token)) {
                    try {
                        last = mapper.readValue(jp, SupervisorResponse.class);
                    } catch (Exception ignored) {
                        // not a valid SupervisorResponse at this position — keep scanning
                    }
                }
            }
        } catch (Exception ignored) {
            // malformed JSON stream — fall through
        }
        return last != null ? Optional.of(last) : Optional.empty();
    }

    /**
     * What a worker is given: the goal, plus the supervisor's instructions, what it supervises, its
     * guardrails and the user's notes when there are any.
     */
    private static String buildWorkerContext(
            String goal, String instructions, SupervisorCharter charter, List<String> userNotes) {
        StringBuilder sb = new StringBuilder();
        boolean plain = true;
        if (instructions != null && !instructions.isBlank()) {
            sb.append("\n\nSUPERVISOR INSTRUCTIONS:\n").append(instructions);
            plain = false;
        }
        if (charter.scope() != null) {
            sb.append("\n\nWHAT THE SUPERVISOR SUPERVISES:\n").append(charter.scope());
            plain = false;
        }
        if (charter.guardrails() != null) {
            sb.append("\n\nGUARDRAILS (you must follow them):\n").append(charter.guardrails());
            plain = false;
        }
        if (!userNotes.isEmpty()) {
            sb.append("\n\nNOTES FROM THE USER:\n").append(String.join("\n", userNotes));
            plain = false;
        }
        return plain ? goal : "GOAL: " + goal + sb;
    }

    /** The privileges the supervisor grants, and the check a worker makes before it answers. */
    private static NodeBrief workerBrief(SupervisorCharter charter) {
        String verify = null;
        if (charter.verifyWorkers()) {
            verify =
                    "Before your answer goes to the supervisor, check it against the supervisor's"
                            + " instructions"
                            + (charter.guardrails() == null
                                    ? ""
                                    : " and these guardrails:\n" + charter.guardrails())
                            + "\nFix whatever breaks them. Reply with your final answer and"
                            + " nothing else.";
        }
        return new NodeBrief(null, verify, charter.privileges());
    }

    /** A worker's answer for the log; shortcut: cut at 4000 characters, the report keeps all. */
    private static String answerText(NodeResult r) {
        String text =
                r.status() == AgentExecutionStatus.COMPLETED
                        ? String.valueOf(r.output())
                        : "Failed (" + r.status() + (r.output() == null ? ")" : "): " + r.output());
        return text.length() > 4000 ? text.substring(0, 4000) + "\n[cut]" : text;
    }

    private String buildSupervisorContext(
            String goal,
            List<WorkspaceKnowledge> reports,
            int iteration,
            List<WorkflowNode> workers,
            String mergeNotes,
            SupervisorCharter charter,
            List<String> userNotes) {
        StringBuilder sb = new StringBuilder();
        sb.append("GOAL: ").append(goal).append("\n\n");
        sb.append("ITERATION: ").append(iteration).append("\n\n");
        if (charter.scope() != null) {
            sb.append("WHAT YOU SUPERVISE:\n").append(charter.scope()).append("\n\n");
        }
        if (charter.guardrails() != null) {
            sb.append("GUARDRAILS you give the workers and must enforce on their answers:\n")
                    .append(charter.guardrails())
                    .append("\n\n");
        }
        if (charter.privileges() != null) {
            sb.append("PRIVILEGES you grant the workers: they may act without asking up to '")
                    .append(charter.privileges().name().toLowerCase(Locale.ROOT))
                    .append("'.\n\n");
        }
        if (!userNotes.isEmpty()) {
            sb.append("NOTES FROM THE USER (they override the above):\n")
                    .append(String.join("\n", userNotes))
                    .append("\n\n");
        }
        sb.append("WORKERS YOU CAN DISPATCH TO:\n");
        for (WorkflowNode worker : workers) {
            sb.append("- ").append(worker.getId());
            if (worker.getLabel() != null && !worker.getLabel().isBlank()) {
                sb.append(" (").append(worker.getLabel()).append(")");
            }
            sb.append("\n");
        }
        sb.append(
                """

                RESPONSE FORMAT: finish your answer with one JSON object and nothing after it:
                {"done": false, "dispatchTo": ["<worker id>", ...], "message": "<instructions for those workers>"}
                Use "done": true with an empty "dispatchTo" once the goal is met. Only the worker ids \
                listed above are valid.

                """);
        if (reports.isEmpty()) {
            sb.append("No worker reports yet.\n");
        } else {
            sb.append("WORKER REPORTS:\n");
            for (WorkspaceKnowledge r : reports) {
                sb.append("- ")
                        .append(r.getTitle())
                        .append(": ")
                        .append(r.getContent())
                        .append("\n");
            }
        }
        if (mergeNotes != null && !mergeNotes.isBlank()) {
            sb.append("\nWORKSPACE (file changes of the last batch):\n")
                    .append(mergeNotes)
                    .append("\n");
        }
        return sb.toString();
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
