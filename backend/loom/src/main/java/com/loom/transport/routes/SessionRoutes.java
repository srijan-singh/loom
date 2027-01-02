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
package com.loom.transport.routes;

import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import com.loom.domain.AgentExecution;
import com.loom.domain.Session;
import com.loom.domain.SessionMessage;
import com.loom.domain.SessionStatus;
import com.loom.engine.SessionCleanup;
import com.loom.engine.WorkflowEngine;
import com.loom.engine.agent.PermissionDecision;
import com.loom.engine.agent.PermissionStore;
import com.loom.engine.graph.SupervisorResponse;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.SessionMessageRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.transport.SSEManager;

/**
 * Registers the HTTP routes that manage {@link com.loom.domain.Session} lifecycle:
 *
 * <ul>
 *   <li>{@code GET /sessions} — list all sessions; {@code workspaceId} filters, {@code sort=recent}
 *       orders newest first
 *   <li>{@code GET /sessions/{id}/executions} — the session's agent executions
 *   <li>{@code GET /sessions/{id}} — get a session with its execution records
 *   <li>{@code POST /sessions} — create a new session
 *   <li>{@code POST /sessions/prune} — delete sessions last active more than {@code olderThanDays}
 *       ago, unless running or holding unmerged work; returns {@code deleted}, {@code
 *       keptKnowledge}, {@code keptSessions} and {@code leftover}
 *   <li>{@code PATCH /sessions/{id}} — rename a session ({@code {"name": "..."}}; blank clears it)
 *   <li>{@code DELETE /sessions/{id}} — delete a session (409 if active or RUNNING, or 409 {@code
 *       unmerged} unless {@code ?discardUnmerged=true})
 *   <li>{@code POST /sessions/{id}/run} — start async execution of a CREATED session; 202 on
 *       acceptance, 409 if already run, already running or overloaded
 *   <li>{@code POST /sessions/{id}/cancel} — stop a running session; 202, or 409 if not running
 *   <li>{@code GET /sessions/{id}/messages} — the supervisor log, oldest first
 *   <li>{@code POST /sessions/{id}/messages} — {@code {"text"}}: a note to the running supervisor;
 *       201, or 409 if none is running
 *   <li>{@code POST /sessions/{id}/decision/approve} and {@code /decision/override} ({@code
 *       {"reviewId"}}, plus {@code done}, {@code dispatchTo} and {@code message} to override) —
 *       answer the decision the supervisor holds; 200, or 409 if none, or another, is held
 * </ul>
 */
@Slf4j
public class SessionRoutes {

    private final SessionRepository sessionRepository;
    private final WorkflowEngine workflowEngine;
    private final AgentExecutionRepository executionRepository;
    private final PermissionStore permissionStore;
    private final SSEManager sseManager;
    private final SessionCleanup cleanup;
    private final SessionMessageRepository messageRepository;

    /**
     * Constructs a SessionRoutes with the required collaborators.
     *
     * @param sessionRepository repository for reading, creating, and deleting session records
     * @param workflowEngine engine used to submit and track async workflow runs
     * @param executionRepository repository for reading agent execution records
     * @param permissionStore store for pending agent permission request futures
     * @param sseManager knows which session announced each pending permission request
     * @param cleanup deletes a session together with its merged git branch
     * @param messageRepository the supervisor log; {@code null} if nothing is stored
     */
    public SessionRoutes(
            SessionRepository sessionRepository,
            WorkflowEngine workflowEngine,
            AgentExecutionRepository executionRepository,
            PermissionStore permissionStore,
            SSEManager sseManager,
            SessionCleanup cleanup,
            SessionMessageRepository messageRepository) {
        this.messageRepository = messageRepository;
        this.sessionRepository = sessionRepository;
        this.workflowEngine = workflowEngine;
        this.executionRepository = executionRepository;
        this.permissionStore = permissionStore;
        this.sseManager = sseManager;
        this.cleanup = cleanup;
    }

    /**
     * Registers all session-related routes on the given router.
     *
     * @param router the Javalin routing API to register routes on
     */
    @SuppressWarnings("checkstyle:NPathComplexity") // one lambda per route
    public void register(JavalinDefaultRoutingApi router) {

        router.get(
                "/sessions",
                ctx -> {
                    String workspaceId = ctx.queryParam("workspaceId");
                    List<Session> sessions =
                            new ArrayList<>(
                                    workspaceId == null || workspaceId.isBlank()
                                            ? sessionRepository.findAll()
                                            : sessionRepository.findByWorkspaceId(workspaceId));
                    if ("recent".equals(ctx.queryParam("sort"))) {
                        sessions.sort(Comparator.comparingLong(Session::getStartedAt).reversed());
                    }
                    ctx.json(sessions);
                });

        router.get(
                "/sessions/{id}/executions",
                ctx -> {
                    String id = ctx.pathParam("id");
                    if (sessionRepository.findById(id).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                    } else {
                        ctx.json(executionRepository.findBySessionId(id));
                    }
                });

        router.get(
                "/sessions/{id}",
                ctx -> {
                    String id = ctx.pathParam("id");
                    Optional<Session> found = sessionRepository.findById(id);
                    if (found.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                    } else {
                        List<AgentExecution> executions = executionRepository.findBySessionId(id);
                        ctx.json(Map.of("session", found.get(), "executions", executions));
                    }
                });

        router.post(
                "/sessions",
                ctx -> {
                    SessionCreateRequest body = ctx.bodyAsClass(SessionCreateRequest.class);
                    if (body.workspaceId == null || body.workspaceId.isBlank()) {
                        ctx.status(400).json(RouteHelper.error("workspaceId is required"));
                        return;
                    }
                    if (body.workflowDefinitionId == null || body.workflowDefinitionId.isBlank()) {
                        ctx.status(400).json(RouteHelper.error("workflowDefinitionId is required"));
                        return;
                    }
                    Optional<Session> created =
                            workflowEngine.createSession(
                                    body.workspaceId, body.workflowDefinitionId);
                    if (created.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    ctx.status(201).json(created.get());
                });

        router.post("/sessions/prune", this::prune);

        router.patch(
                "/sessions/{id}",
                ctx -> {
                    String id = ctx.pathParam("id");
                    Optional<Session> found = sessionRepository.findById(id);
                    if (found.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    SessionRenameRequest body = ctx.bodyAsClass(SessionRenameRequest.class);
                    String name = body.name == null ? "" : body.name.trim();
                    sessionRepository.rename(id, name.isEmpty() ? null : name);
                    ctx.json(sessionRepository.findById(id).orElseThrow());
                });

        router.delete("/sessions/{id}", this::delete);

        // ── permission allow/deny ─────────────────────────────────────────────

        router.post(
                "/sessions/{id}/permissions/{requestId}/allow",
                ctx -> {
                    String sessionId = ctx.pathParam("id");
                    String requestId = ctx.pathParam("requestId");
                    Optional<Session> sessionOpt = sessionRepository.findById(sessionId);
                    if (sessionOpt.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    boolean resolved =
                            sseManager.isPermissionPendingFor(sessionId, requestId)
                                    && permissionStore.resolve(requestId, PermissionDecision.ALLOW);
                    if (!resolved) {
                        ctx.status(404)
                                .json(
                                        RouteHelper.error(
                                                "permission request not found: " + requestId));
                        return;
                    }
                    ctx.status(200).json(Map.of("status", "allowed", "requestId", requestId));
                });

        router.post(
                "/sessions/{id}/permissions/{requestId}/deny",
                ctx -> {
                    String sessionId = ctx.pathParam("id");
                    String requestId = ctx.pathParam("requestId");
                    Optional<Session> sessionOpt = sessionRepository.findById(sessionId);
                    if (sessionOpt.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    boolean resolved =
                            sseManager.isPermissionPendingFor(sessionId, requestId)
                                    && permissionStore.resolve(requestId, PermissionDecision.DENY);
                    if (!resolved) {
                        ctx.status(404)
                                .json(
                                        RouteHelper.error(
                                                "permission request not found: " + requestId));
                        return;
                    }
                    ctx.status(200).json(Map.of("status", "denied", "requestId", requestId));
                });

        router.post(
                "/sessions/{id}/cancel",
                ctx -> {
                    String sessionId = ctx.pathParam("id");
                    if (sessionRepository.findById(sessionId).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    if (!workflowEngine.cancel(sessionId)) {
                        ctx.status(409)
                                .json(Map.of("status", "not running", "sessionId", sessionId));
                        return;
                    }
                    ctx.status(202).json(Map.of("status", "cancelling", "sessionId", sessionId));
                });

        router.post(
                "/sessions/{id}/stop",
                ctx -> {
                    String sessionId = ctx.pathParam("id");
                    if (sessionRepository.findById(sessionId).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    if (!workflowEngine.cancel(sessionId)) {
                        ctx.status(409)
                                .json(Map.of("status", "not running", "sessionId", sessionId));
                        return;
                    }
                    ctx.status(202).json(Map.of("status", "stopping", "sessionId", sessionId));
                });

        registerSupervisorLog(router);

        router.post(
                "/sessions/{id}/run",
                ctx -> {
                    String sessionId = ctx.pathParam("id");
                    Optional<Session> sessionOpt = sessionRepository.findById(sessionId);
                    if (sessionOpt.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    // A session runs once; results of an earlier run must not mix with a new one.
                    if (sessionOpt.get().getStatus() != SessionStatus.CREATED) {
                        ctx.status(409)
                                .json(
                                        Map.of(
                                                "status",
                                                "conflict",
                                                "sessionId",
                                                sessionId,
                                                "sessionStatus",
                                                String.valueOf(sessionOpt.get().getStatus())));
                        return;
                    }

                    // Resolve input context from query param or body
                    String inputContext = ctx.queryParam("prompt");
                    if (inputContext == null || inputContext.isBlank()) {
                        String rawBody = ctx.body();
                        if (!rawBody.isBlank()) {
                            try {
                                SessionRunRequest req = ctx.bodyAsClass(SessionRunRequest.class);
                                inputContext = req.prompt != null ? req.prompt : "";
                            } catch (Exception ignored) {
                                inputContext = rawBody;
                            }
                        } else {
                            inputContext = "";
                        }
                    }
                    final String finalInput = inputContext;

                    boolean accepted = workflowEngine.runAsync(sessionId, finalInput);
                    if (!accepted) {
                        ctx.status(409).json(Map.of("status", "conflict", "sessionId", sessionId));
                        return;
                    }
                    ctx.status(202).json(Map.of("status", "started", "sessionId", sessionId));
                });
    }

    /** The supervisor log, the user's notes to it, and the user's answer to a held decision. */
    private void registerSupervisorLog(JavalinDefaultRoutingApi router) {
        router.get(
                "/sessions/{id}/messages",
                ctx -> {
                    String id = ctx.pathParam("id");
                    if (sessionRepository.findById(id).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                    } else {
                        ctx.json(
                                messageRepository == null
                                        ? List.of()
                                        : messageRepository.findBySessionId(id));
                    }
                });

        router.post(
                "/sessions/{id}/messages",
                ctx -> {
                    String id = ctx.pathParam("id");
                    if (sessionRepository.findById(id).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    SessionNoteRequest body = ctx.bodyAsClass(SessionNoteRequest.class);
                    if (body.text == null || body.text.isBlank()) {
                        ctx.status(400).json(RouteHelper.error("text is required"));
                        return;
                    }
                    Optional<SessionMessage> sent =
                            workflowEngine.supervisorDesk().note(id, body.text.trim());
                    if (sent.isEmpty()) {
                        ctx.status(409).json(Map.of("status", "no supervisor running"));
                        return;
                    }
                    ctx.status(201).json(sent.get());
                });

        router.post("/sessions/{id}/decision/approve", ctx -> answerDecision(ctx, false));

        router.post("/sessions/{id}/decision/override", ctx -> answerDecision(ctx, true));
    }

    /**
     * Approves, or replaces ({@code override}), the decision the supervisor holds. The body names
     * the {@code reviewId} the user saw; another (or no) held decision is 409.
     */
    private void answerDecision(Context ctx, boolean override) {
        String id = ctx.pathParam("id");
        if (sessionRepository.findById(id).isEmpty()) {
            ctx.status(404).json(RouteHelper.notFound());
            return;
        }
        DecisionRequest body = ctx.bodyAsClass(DecisionRequest.class);
        SupervisorResponse replacement = null;
        if (override) {
            replacement = new SupervisorResponse();
            replacement.setDone(body.done);
            replacement.setDispatchTo(body.dispatchTo);
            replacement.setMessage(body.message);
        }
        if (workflowEngine.supervisorDesk().decide(id, body.reviewId, replacement)) {
            ctx.json(Map.of("status", override ? "overridden" : "approved"));
        } else {
            ctx.status(409).json(Map.of("status", "no decision held"));
        }
    }

    /**
     * {@code DELETE /sessions/{id}}: 404, 409 while running, else 200 with {@code leftover}.
     * Deletes the session with its worktrees and branches, or nothing: 409 {@code unmerged} (with
     * the {@code branches}) if git does not consider them merged, unless {@code
     * ?discardUnmerged=true}.
     */
    private void delete(Context ctx) {
        String id = ctx.pathParam("id");
        boolean discard = "true".equals(ctx.queryParam("discardUnmerged"));
        SessionCleanup.Plan[] plan = new SessionCleanup.Plan[1];
        boolean[] found = {false};
        boolean[] done = {false};
        boolean idle =
                workflowEngine.tryDeleteSession(
                        id,
                        () -> {
                            Optional<Session> current = sessionRepository.findById(id);
                            if (current.isEmpty()) {
                                return;
                            }
                            found[0] = true;
                            plan[0] = cleanup.plan(List.of(current.get()));
                            if (plan[0].unmerged().isEmpty() || discard) {
                                sessionRepository.delete(id);
                                done[0] = true;
                            }
                        });
        if (!idle) {
            ctx.status(409).json(Map.of("status", "conflict", "sessionId", id));
            return;
        }
        if (!found[0]) {
            ctx.status(404).json(RouteHelper.notFound());
            return;
        }
        if (!done[0]) {
            ctx.status(409).json(Map.of("status", "unmerged", "branches", plan[0].unmerged()));
            return;
        }
        ctx.json(Map.of("leftover", plan[0].remove()));
    }

    /**
     * {@code POST /sessions/prune}: deletes sessions last active before the cutoff, each one whole
     * or not at all. A session whose git work is not merged is kept ({@code keptSessions}), since
     * nobody is asking. Also reports the knowledge entries kept (they outlive their session) and
     * anything git could not remove ({@code leftover}).
     */
    private void prune(Context ctx) {
        PruneRequest body = ctx.bodyAsClass(PruneRequest.class);
        if (body.olderThanDays == null || body.olderThanDays < 1) {
            ctx.status(400).json(RouteHelper.error("olderThanDays must be >= 1"));
            return;
        }
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(body.olderThanDays);
        int[] deleted = {0};
        int[] keptKnowledge = {0};
        int[] keptSessions = {0};
        List<SessionCleanup.Plan> plans = new ArrayList<>();
        List<String> leftover = new ArrayList<>();
        try {
            for (Session snapshot : sessionRepository.findAll()) {
                workflowEngine.tryDeleteSession(
                        snapshot.getId(),
                        () -> {
                            Optional<Session> current =
                                    sessionRepository.findById(snapshot.getId());
                            if (current.isEmpty()) {
                                return;
                            }
                            Session s = current.get();
                            long last =
                                    s.getCompletedAt() != null
                                            ? s.getCompletedAt()
                                            : s.getStartedAt();
                            if (last >= cutoff || s.getStatus() == SessionStatus.RUNNING) {
                                return;
                            }
                            SessionCleanup.Plan plan = cleanup.plan(List.of(s));
                            if (!plan.unmerged().isEmpty()) {
                                keptSessions[0]++;
                                return;
                            }
                            keptKnowledge[0] += sessionRepository.countKnowledge(s.getId());
                            sessionRepository.delete(s.getId());
                            plans.add(plan);
                            deleted[0]++;
                        });
            }
        } finally {
            // Sessions already deleted from the database must have their git cleaned, even if
            // a later candidate failed.
            for (SessionCleanup.Plan plan : plans) {
                leftover.addAll(plan.remove());
            }
        }
        ctx.json(
                Map.of(
                        "deleted", deleted[0],
                        "keptKnowledge", keptKnowledge[0],
                        "keptSessions", keptSessions[0],
                        "leftover", leftover));
    }

    /** Simple request body for POST /sessions. Fields are public for Jackson deserialisation. */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    public static final class SessionCreateRequest {
        public String workspaceId;
        public String workflowDefinitionId;
    }

    /** Request body for POST /sessions/prune. */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    public static final class PruneRequest {
        public Integer olderThanDays;
    }

    /** Request body for PATCH /sessions/{id}. A blank name clears the name. */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    public static final class SessionRenameRequest {
        public String name;
    }

    /** Request body for POST /sessions/{id}/messages. */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    public static final class SessionNoteRequest {
        public String text;
    }

    /**
     * Request body for POST /sessions/{id}/decision/approve and /override; the decision fields
     * apply to an override only.
     */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    public static final class DecisionRequest {
        public String reviewId;
        public boolean done;
        public List<String> dispatchTo;
        public String message;
    }

    /** Request body for POST /sessions/{id}/run. Fields are public for Jackson deserialisation. */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    public static final class SessionRunRequest {
        public String prompt;
    }
}
