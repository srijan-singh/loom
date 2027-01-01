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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.loom.domain.AgentExecution;
import com.loom.domain.Session;
import com.loom.domain.Workspace;
import com.loom.domain.WorkspaceKnowledge;
import com.loom.engine.SessionCleanup;
import com.loom.engine.WorkflowEngine;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkflowRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import com.loom.storage.repository.WorkspaceRepository;

public class WorkspaceRoutes {

    /** A workspace as listed: its fields plus how many workflows and sessions it has. */
    record WorkspaceSummary(
            String id,
            String name,
            String description,
            long createdAt,
            int workflowCount,
            int sessionCount,
            long lastActiveAt) {

        /** {@code lastActiveAt} is the latest session start or end, or the creation time. */
        static WorkspaceSummary of(Workspace w, int workflowCount, List<Session> sessions) {
            long lastActive = w.getCreatedAt();
            for (Session s : sessions) {
                lastActive = Math.max(lastActive, s.getStartedAt());
                if (s.getCompletedAt() != null) {
                    lastActive = Math.max(lastActive, s.getCompletedAt());
                }
            }
            return new WorkspaceSummary(
                    w.getId(),
                    w.getName(),
                    w.getDescription(),
                    w.getCreatedAt(),
                    workflowCount,
                    sessions.size(),
                    lastActive);
        }
    }

    /**
     * A knowledge entry plus the agent and session that wrote it; both null when that execution is
     * gone, in which case {@code removedSession} names the deleted session, if it was one.
     */
    record KnowledgeView(
            String id,
            String workspaceId,
            String sourceExecutionId,
            String title,
            String content,
            List<String> tags,
            long createdAt,
            String agentDefinitionId,
            String sessionId,
            String removedSession) {

        static KnowledgeView of(WorkspaceKnowledge k, AgentExecution source) {
            return new KnowledgeView(
                    k.getId(),
                    k.getWorkspaceId(),
                    k.getSourceExecutionId(),
                    k.getTitle(),
                    k.getContent(),
                    k.getTags(),
                    k.getCreatedAt(),
                    source == null ? null : source.getAgentDefinitionId(),
                    source == null ? null : source.getSessionId(),
                    k.getSourceSessionLabel());
        }
    }

    private final WorkspaceRepository workspaceRepository;
    private final SessionRepository sessionRepository;
    private final AgentExecutionRepository executionRepository;
    private final WorkspaceKnowledgeRepository knowledgeRepository;
    private final WorkflowRepository workflowRepository;
    private final WorkflowEngine workflowEngine;
    private final SessionCleanup cleanup;

    public WorkspaceRoutes(
            WorkspaceRepository workspaceRepository,
            SessionRepository sessionRepository,
            AgentExecutionRepository executionRepository,
            WorkspaceKnowledgeRepository knowledgeRepository,
            WorkflowRepository workflowRepository,
            WorkflowEngine workflowEngine,
            SessionCleanup cleanup) {
        this.cleanup = cleanup;
        this.workspaceRepository = workspaceRepository;
        this.sessionRepository = sessionRepository;
        this.executionRepository = executionRepository;
        this.knowledgeRepository = knowledgeRepository;
        this.workflowRepository = workflowRepository;
        this.workflowEngine = workflowEngine;
    }

    public void register(JavalinDefaultRoutingApi router) {

        // GET /workspaces — list all, each with workflowCount, sessionCount and lastActiveAt
        router.get(
                "/workspaces",
                ctx -> {
                    List<WorkspaceSummary> out = new ArrayList<>();
                    for (Workspace w : workspaceRepository.findAll()) {
                        out.add(
                                WorkspaceSummary.of(
                                        w,
                                        workspaceRepository.countWorkflows(w.getId()),
                                        sessionRepository.findByWorkspaceId(w.getId())));
                    }
                    ctx.json(out);
                });

        // POST /workspaces — create and return 201
        router.post(
                "/workspaces",
                ctx -> {
                    Workspace body = ctx.bodyAsClass(Workspace.class);
                    if (body.getName() == null || body.getName().isBlank()) {
                        ctx.status(400).json(RouteHelper.error("name is required"));
                        return;
                    }
                    body.setCreatedAt(System.currentTimeMillis());
                    workspaceRepository.save(body);
                    ctx.status(201).json(body);
                });

        // GET /workspaces/{id} — find by id or 404
        router.get(
                "/workspaces/{id}",
                ctx -> {
                    String id = ctx.pathParam("id");
                    Optional<Workspace> found = workspaceRepository.findById(id);
                    if (found.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                    } else {
                        ctx.json(found.get());
                    }
                });

        // PUT /workspaces/{id} — rename (and optionally re-describe)
        router.put(
                "/workspaces/{id}",
                ctx -> {
                    Optional<Workspace> found = workspaceRepository.findById(ctx.pathParam("id"));
                    if (found.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    Workspace body = ctx.bodyAsClass(Workspace.class);
                    if (body.getName() == null || body.getName().isBlank()) {
                        ctx.status(400).json(RouteHelper.error("name is required"));
                        return;
                    }
                    Workspace existing = found.get();
                    existing.setName(body.getName());
                    if (body.getDescription() != null) {
                        existing.setDescription(body.getDescription());
                    }
                    if (!workspaceRepository.update(existing)) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    ctx.json(existing);
                });

        // DELETE /workspaces/{id} — removes the workspace with its workflows, sessions, knowledge,
        // worktrees and branches (D-017), all or nothing. 409 "conflict" while a session runs;
        // 409 "unmerged" (with the branches) if git does not consider their work merged, unless
        // ?discardUnmerged=true.
        router.delete(
                "/workspaces/{id}",
                ctx -> {
                    String id = ctx.pathParam("id");
                    if (workspaceRepository.findById(id).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    boolean discard = "true".equals(ctx.queryParam("discardUnmerged"));
                    SessionCleanup.Plan[] plan = new SessionCleanup.Plan[1];
                    boolean[] done = {false};
                    boolean idle =
                            workflowEngine.tryDeleteWorkspace(
                                    id,
                                    () -> {
                                        plan[0] =
                                                cleanup.plan(
                                                        sessionRepository.findByWorkspaceId(id));
                                        if (plan[0].unmerged().isEmpty() || discard) {
                                            workspaceRepository.delete(id);
                                            done[0] = true;
                                        }
                                    });
                    if (!idle) {
                        ctx.status(409).json(Map.of("status", "conflict", "workspaceId", id));
                    } else if (!done[0]) {
                        ctx.status(409)
                                .json(Map.of("status", "unmerged", "branches", plan[0].unmerged()));
                    } else {
                        plan[0].remove();
                        ctx.status(204);
                    }
                });

        // GET /workspaces/{id}/knowledge — reports written in this workspace, newest first. Each
        // entry also carries the agentDefinitionId and sessionId of the execution that wrote it
        // (null when that execution is gone).
        router.get(
                "/workspaces/{id}/knowledge",
                ctx -> {
                    String id = ctx.pathParam("id");
                    if (workspaceRepository.findById(id).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    List<WorkspaceKnowledge> entries =
                            new ArrayList<>(knowledgeRepository.findByWorkspaceId(id));
                    entries.sort(
                            Comparator.comparingLong(WorkspaceKnowledge::getCreatedAt).reversed());
                    ctx.json(entries.stream().map(this::view).toList());
                });

        // GET /workspaces/{id}/knowledge/search?q= — title or content contains q, newest first.
        // Registered before {knowledgeId}, or "search" would be read as an id.
        router.get(
                "/workspaces/{id}/knowledge/search",
                ctx -> {
                    String id = ctx.pathParam("id");
                    if (workspaceRepository.findById(id).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    String q = ctx.queryParam("q");
                    if (q == null || q.isBlank()) {
                        ctx.status(400).json(RouteHelper.error("q is required"));
                        return;
                    }
                    ctx.json(
                            knowledgeRepository.searchByWorkspaceId(id, q).stream()
                                    .map(this::view)
                                    .toList());
                });

        // GET /workspaces/{id}/knowledge/{knowledgeId} — 404 if missing or in another workspace
        router.get(
                "/workspaces/{id}/knowledge/{knowledgeId}",
                ctx -> {
                    Optional<WorkspaceKnowledge> found = findKnowledge(ctx);
                    if (found.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                    } else {
                        ctx.json(view(found.get()));
                    }
                });

        // DELETE /workspaces/{id}/knowledge/{knowledgeId} — 204, or 404 as for GET
        router.delete(
                "/workspaces/{id}/knowledge/{knowledgeId}",
                ctx -> {
                    Optional<WorkspaceKnowledge> found = findKnowledge(ctx);
                    if (found.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    knowledgeRepository.delete(found.get().getId());
                    ctx.status(204);
                });

        // GET /workspaces/{id}/workflows — workflows linked to this workspace
        router.get(
                "/workspaces/{id}/workflows",
                ctx -> {
                    String id = ctx.pathParam("id");
                    if (workspaceRepository.findById(id).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    ctx.json(workflowRepository.findByWorkspaceId(id));
                });

        // POST /workspaces/{id}/workflows/{workflowId} — associate workflow with workspace
        router.post(
                "/workspaces/{id}/workflows/{workflowId}",
                ctx -> {
                    String workspaceId = ctx.pathParam("id");
                    String workflowId = ctx.pathParam("workflowId");
                    if (workspaceRepository.findById(workspaceId).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    if (workflowRepository.findById(workflowId).isEmpty()) {
                        ctx.status(404)
                                .json(RouteHelper.error("workflow not found: " + workflowId));
                        return;
                    }
                    if (!workflowRepository.linkWorkspace(workspaceId, workflowId)) {
                        ctx.status(409)
                                .json(
                                        RouteHelper.error(
                                                "workflow belongs to another workspace; "
                                                        + "duplicate it instead"));
                        return;
                    }
                    ctx.status(200)
                            .json(
                                    Map.of(
                                            "status",
                                            "linked",
                                            "workspaceId",
                                            workspaceId,
                                            "workflowId",
                                            workflowId));
                });
    }

    private KnowledgeView view(WorkspaceKnowledge k) {
        AgentExecution source =
                k.getSourceExecutionId() == null
                        ? null
                        : executionRepository.findById(k.getSourceExecutionId()).orElse(null);
        return KnowledgeView.of(k, source);
    }

    /** The entry named by the path, if it exists in the path's workspace. */
    private Optional<WorkspaceKnowledge> findKnowledge(Context ctx) {
        String workspaceId = ctx.pathParam("id");
        return knowledgeRepository
                .findById(ctx.pathParam("knowledgeId"))
                .filter(k -> workspaceId.equals(k.getWorkspaceId()));
    }
}
