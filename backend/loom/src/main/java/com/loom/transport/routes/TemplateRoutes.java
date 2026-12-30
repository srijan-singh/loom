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

import io.javalin.router.JavalinDefaultRoutingApi;

import java.util.List;

import com.loom.domain.WorkflowType;
import com.loom.engine.template.TemplateDefinition;
import com.loom.engine.template.TemplateEngine;
import com.loom.engine.template.TemplateLoader;
import com.loom.engine.template.TemplateNotFoundException;
import com.loom.engine.template.UserContext;
import com.loom.storage.repository.WorkspaceRepository;

public class TemplateRoutes {

    /** A template as listed. */
    record TemplateSummary(
            String id,
            String name,
            String description,
            String icon,
            List<String> requiredCapabilities,
            WorkflowType workflowType) {}

    record ApplyRequest(String workspaceId, UserContext userContext) {}

    private final TemplateLoader loader;
    private final TemplateEngine engine;
    private final WorkspaceRepository workspaceRepository;

    public TemplateRoutes(
            TemplateLoader loader, TemplateEngine engine, WorkspaceRepository workspaceRepository) {
        this.loader = loader;
        this.engine = engine;
        this.workspaceRepository = workspaceRepository;
    }

    public void register(JavalinDefaultRoutingApi router) {

        // GET /templates — list
        router.get(
                "/templates",
                ctx ->
                        ctx.json(
                                loader.loadAll().stream()
                                        .map(
                                                t ->
                                                        new TemplateSummary(
                                                                t.getId(),
                                                                t.getName(),
                                                                t.getDescription(),
                                                                t.getIcon(),
                                                                t.getRequiredCapabilities(),
                                                                t.getWorkflowType()))
                                        .toList()));

        // GET /templates/{id} — the full definition or 404
        router.get(
                "/templates/{id}",
                ctx -> {
                    try {
                        TemplateDefinition t = loader.loadById(ctx.pathParam("id"));
                        ctx.json(t);
                    } catch (TemplateNotFoundException e) {
                        ctx.status(404).json(RouteHelper.notFound());
                    }
                });

        // POST /templates/{id}/assemble — body: UserContext; returns the unsaved workflow
        router.post(
                "/templates/{id}/assemble",
                ctx -> {
                    try {
                        UserContext userContext =
                                ctx.body().isBlank()
                                        ? new UserContext()
                                        : ctx.bodyAsClass(UserContext.class);
                        ctx.json(engine.assemble(ctx.pathParam("id"), userContext));
                    } catch (TemplateNotFoundException e) {
                        ctx.status(404).json(RouteHelper.notFound());
                    }
                });

        // POST /templates/{id}/apply — body: {workspaceId, userContext}; saves and links, 201
        router.post(
                "/templates/{id}/apply",
                ctx -> {
                    // Javalin throws on an empty or literal null body instead of returning null
                    String raw = ctx.body().trim();
                    ApplyRequest body =
                            raw.isEmpty() || "null".equals(raw)
                                    ? null
                                    : ctx.bodyAsClass(ApplyRequest.class);
                    if (body == null
                            || body.workspaceId() == null
                            || body.workspaceId().isBlank()) {
                        ctx.status(400).json(RouteHelper.error("workspaceId is required"));
                        return;
                    }
                    if (workspaceRepository.findById(body.workspaceId()).isEmpty()) {
                        ctx.status(404).json(RouteHelper.notFound());
                        return;
                    }
                    UserContext userContext =
                            body.userContext() == null ? new UserContext() : body.userContext();
                    try {
                        ctx.status(201)
                                .json(
                                        engine.apply(
                                                ctx.pathParam("id"),
                                                body.workspaceId(),
                                                userContext));
                    } catch (TemplateNotFoundException e) {
                        ctx.status(404).json(RouteHelper.notFound());
                    }
                });
    }
}
