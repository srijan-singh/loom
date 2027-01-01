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

import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.loom.domain.Session;
import com.loom.domain.WorkflowDefinition;
import com.loom.engine.SessionCleanup;
import com.loom.engine.WorkflowEngine;
import com.loom.engine.graph.GraphResolver;
import com.loom.engine.graph.InvalidWorkflowException;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkflowRepository;

public class WorkflowRoutes {

    private final WorkflowRepository workflowRepository;
    private final GraphResolver graphResolver;
    private final SessionRepository sessionRepository;
    private final WorkflowEngine workflowEngine;
    private final SessionCleanup cleanup;

    public WorkflowRoutes(
            WorkflowRepository workflowRepository,
            GraphResolver graphResolver,
            SessionRepository sessionRepository,
            WorkflowEngine workflowEngine,
            SessionCleanup cleanup) {
        this.workflowRepository = workflowRepository;
        this.graphResolver = graphResolver;
        this.sessionRepository = sessionRepository;
        this.workflowEngine = workflowEngine;
        this.cleanup = cleanup;
    }

    public void register(JavalinDefaultRoutingApi router) {

        // GET /workflows — list all
        router.get("/workflows", ctx -> ctx.json(workflowRepository.findAll()));

        // POST /workflows — validate graph, save, return 201
        router.post(
                "/workflows",
                ctx -> {
                    WorkflowDefinition body = ctx.bodyAsClass(WorkflowDefinition.class);
                    if (body.getName() == null || body.getName().isBlank()) {
                        ctx.status(400).json(RouteHelper.error("name is required"));
                        return;
                    }
                    if (body.getType() == null) {
                        ctx.status(400).json(RouteHelper.error("type is required"));
                        return;
                    }
                    try {
                        graphResolver.resolve(body);
                    } catch (InvalidWorkflowException e) {
                        ctx.status(400).json(RouteHelper.error(e.getMessage()));
                        return;
                    }
                    long now = System.currentTimeMillis();
                    body.setCreatedAt(now);
                    body.setUpdatedAt(now);
                    workflowRepository.save(body);
                    ctx.status(201).json(body);
                });

        // GET /workflows/{id} — find by id or 404
        router.get(
                "/workflows/{id}",
                ctx -> {
                    String id = ctx.pathParam("id");
                    Optional<WorkflowDefinition> found = workflowRepository.findById(id);
                    if (found.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                    } else {
                        ctx.json(found.get());
                    }
                });

        // PUT /workflows/{id} — validate graph, merge, save, return 200
        router.put(
                "/workflows/{id}",
                ctx -> {
                    String id = ctx.pathParam("id");
                    Optional<WorkflowDefinition> existingOpt = workflowRepository.findById(id);
                    if (existingOpt.isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    WorkflowDefinition existing = existingOpt.get();
                    WorkflowDefinition body = ctx.bodyAsClass(WorkflowDefinition.class);
                    // merge non-null fields
                    if (body.getName() != null && !body.getName().isBlank()) {
                        existing.setName(body.getName());
                    }
                    if (body.getType() != null) {
                        existing.setType(body.getType());
                    }
                    if (body.getNodes() != null) {
                        existing.setNodes(body.getNodes());
                    }
                    if (body.getEdges() != null) {
                        existing.setEdges(body.getEdges());
                    }
                    if (body.getCreatedBy() != null) {
                        existing.setCreatedBy(body.getCreatedBy());
                    }
                    if (body.getMetadata() != null) {
                        existing.setMetadata(body.getMetadata());
                    }
                    existing.setUpdatedAt(System.currentTimeMillis());
                    try {
                        graphResolver.resolve(existing);
                    } catch (InvalidWorkflowException e) {
                        ctx.status(400).json(RouteHelper.error(e.getMessage()));
                        return;
                    }
                    workflowRepository.save(existing);
                    ctx.status(200).json(existing);
                });

        router.delete("/workflows/{id}", this::delete);
    }

    /** What a workflow delete found and did, filled in under the engine's lock. */
    private static final class Removal {
        private int sessions;
        private int knowledge;
        private SessionCleanup.Plan plan;
        private boolean done;
    }

    /**
     * {@code DELETE /workflows/{id}}: deletes the workflow with its sessions, executions, worktrees
     * and branches (D-017), all or nothing. 404; 409 {@code conflict} while one of its sessions
     * runs; 409 {@code unmerged} (with the {@code branches}) if git does not consider their work
     * merged, unless {@code ?discardUnmerged=true}. Replies {@code deletedSessions}, {@code
     * keptKnowledge} (reports stay in workspace knowledge) and {@code leftover} (what git could not
     * remove).
     */
    private void delete(Context ctx) {
        String id = ctx.pathParam("id");
        if (workflowRepository.findById(id).isEmpty()) {
            ctx.status(404).json(RouteHelper.notFound());
            return;
        }
        boolean discard = "true".equals(ctx.queryParam("discardUnmerged"));
        Removal removal = new Removal();
        boolean idle =
                workflowEngine.tryDeleteWorkflow(
                        id,
                        () -> {
                            List<Session> sessions = sessionRepository.findByWorkflowId(id);
                            removal.plan = cleanup.plan(sessions);
                            if (!removal.plan.unmerged().isEmpty() && !discard) {
                                return;
                            }
                            sessionRepository.inTransaction(
                                    () -> {
                                        for (Session s : sessions) {
                                            removal.knowledge +=
                                                    sessionRepository.countKnowledge(s.getId());
                                            sessionRepository.delete(s.getId());
                                        }
                                        workflowRepository.delete(id);
                                    });
                            removal.sessions = sessions.size();
                            removal.done = true;
                        });
        if (!idle) {
            ctx.status(409).json(Map.of("status", "conflict", "workflowId", id));
            return;
        }
        if (!removal.done) {
            ctx.status(409).json(Map.of("status", "unmerged", "branches", removal.plan.unmerged()));
            return;
        }
        ctx.json(
                Map.of(
                        "deletedSessions", removal.sessions,
                        "keptKnowledge", removal.knowledge,
                        "leftover", removal.plan.remove()));
    }
}
