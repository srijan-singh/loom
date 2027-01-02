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
package com.loom.transport;

import io.javalin.Javalin;
import io.javalin.http.UnauthorizedResponse;
import lombok.extern.slf4j.Slf4j;

import com.loom.engine.SessionCleanup;
import com.loom.engine.SessionGit;
import com.loom.engine.WorkflowEngine;
import com.loom.engine.agent.AgentBackend;
import com.loom.engine.agent.AgentConnection;
import com.loom.engine.agent.PermissionStore;
import com.loom.engine.graph.GraphResolver;
import com.loom.engine.template.TemplateEngine;
import com.loom.engine.template.TemplateLoader;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.AgentRepository;
import com.loom.storage.repository.SessionMessageRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkflowRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import com.loom.storage.repository.WorkspaceRepository;
import com.loom.transport.routes.AgentRoutes;
import com.loom.transport.routes.SessionRoutes;
import com.loom.transport.routes.TemplateRoutes;
import com.loom.transport.routes.WorkflowRoutes;
import com.loom.transport.routes.WorkspaceRoutes;

@Slf4j
@SuppressWarnings("checkstyle:ClassDataAbstractionCoupling") // wires every route class
public class LocalServer {

    private static final String EVENTS_ENDPOINT = "/events";

    /**
     * Header name sent on REST requests (e.g. {@code curl -H 'X-Loom-Token: <token>'
     * http://localhost:<port>/...}).
     */
    private static final String TOKEN_HEADER = "X-Loom-Token";

    /**
     * Query parameter name for SSE clients ({@code GET /events?token=<token>}).
     *
     * <p>Standard browser/platform EventSource implementations do not support custom request
     * headers, so token parameter fallback is supported for SSE streams.
     */
    private static final String TOKEN_PARAM = "token";

    private final String expectedToken;
    private final SSEManager sseManager;
    private final WorkflowEngine workflowEngine;
    private final AgentRepository agentRepository;
    private final SessionRepository sessionRepository;
    private final AgentExecutionRepository executionRepository;
    private final WorkflowRepository workflowRepository;
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceKnowledgeRepository knowledgeRepository;
    private final GraphResolver graphResolver;
    private AgentConnection agentConnection;
    private AgentBackend agentBackend;
    private SessionGit sessionGit;
    private SessionMessageRepository messageRepository;
    private Javalin app;

    public LocalServer(
            String expectedToken,
            SSEManager sseManager,
            WorkflowEngine workflowEngine,
            AgentRepository agentRepository,
            SessionRepository sessionRepository,
            AgentExecutionRepository executionRepository,
            WorkflowRepository workflowRepository,
            WorkspaceRepository workspaceRepository,
            WorkspaceKnowledgeRepository knowledgeRepository,
            GraphResolver graphResolver) {
        this.expectedToken = expectedToken != null ? expectedToken.strip() : null;
        this.sseManager = sseManager;
        this.workflowEngine = workflowEngine;
        this.agentRepository = agentRepository;
        this.sessionRepository = sessionRepository;
        this.executionRepository = executionRepository;
        this.workflowRepository = workflowRepository;
        this.workspaceRepository = workspaceRepository;
        this.knowledgeRepository = knowledgeRepository;
        this.graphResolver = graphResolver;
    }

    /**
     * Reports the coding-agent connection on {@code GET /health}. Optional; call before {@link
     * #start}.
     */
    public LocalServer withAgentConnection(AgentConnection connection) {
        this.agentConnection = connection;
        return this;
    }

    /**
     * Overrides the backend used by {@code GET /agent/capabilities}. Optional; call before {@link
     * #start}.
     */
    public LocalServer withAgentBackend(AgentBackend backend) {
        this.agentBackend = backend;
        return this;
    }

    /**
     * Sets the repository whose worktrees and branches go when sessions are deleted. Optional;
     * without it sessions have no git footprint. Call before {@link #start}.
     */
    public LocalServer withSessionGit(SessionGit git) {
        this.sessionGit = git;
        return this;
    }

    /** Sets where the supervisor log is read from. Optional; call before {@link #start}. */
    public LocalServer withMessageRepository(SessionMessageRepository repository) {
        this.messageRepository = repository;
        return this;
    }

    public void start(int port) {
        AgentBackend effectiveBackend =
                agentBackend != null
                        ? agentBackend
                        : agentConnection == null ? null : agentConnection.backend();
        AgentRoutes agentRoutes = new AgentRoutes(agentRepository, effectiveBackend);
        SessionCleanup cleanup = new SessionCleanup(executionRepository);
        cleanup.withGit(sessionGit);
        WorkflowRoutes workflowRoutes =
                new WorkflowRoutes(
                        workflowRepository,
                        graphResolver,
                        sessionRepository,
                        workflowEngine,
                        cleanup);
        // Permission decisions must resolve the same store the agent backend blocks on. A
        // connection that failed before its backend was built has no store.
        PermissionStore backendStore =
                agentConnection == null ? null : agentConnection.permissionStore();
        PermissionStore permissionStore =
                backendStore != null ? backendStore : new PermissionStore();
        SessionRoutes sessionRoutes =
                new SessionRoutes(
                        sessionRepository,
                        workflowEngine,
                        executionRepository,
                        permissionStore,
                        sseManager,
                        cleanup,
                        messageRepository);
        WorkspaceRoutes workspaceRoutes =
                new WorkspaceRoutes(
                        workspaceRepository,
                        sessionRepository,
                        executionRepository,
                        knowledgeRepository,
                        workflowRepository,
                        workflowEngine,
                        cleanup);
        TemplateLoader templateLoader = new TemplateLoader();
        TemplateRoutes templateRoutes =
                new TemplateRoutes(
                        templateLoader,
                        new TemplateEngine(templateLoader, agentRepository, workflowRepository),
                        workspaceRepository);

        app =
                Javalin.create(
                                config -> {
                                    config.routes.before(
                                            ctx -> {
                                                if (isInvalidToken(
                                                        ctx.header(TOKEN_HEADER),
                                                        ctx.queryParam(TOKEN_PARAM))) {
                                                    log.warn(
                                                            "Rejected request {} {} due to invalid token",
                                                            ctx.method(),
                                                            ctx.path());
                                                    throw new UnauthorizedResponse();
                                                }
                                            });
                                    // SSE connections are not intercepted by the before-filter
                                    // above; validate the token directly in the SseHandler
                                    // before handing off to SSEManager.
                                    config.routes.sse(
                                            EVENTS_ENDPOINT,
                                            client -> {
                                                if (isInvalidToken(
                                                        client.ctx().header(TOKEN_HEADER),
                                                        client.ctx().queryParam(TOKEN_PARAM))) {
                                                    log.warn(
                                                            "Rejected SSE connection due to invalid token");
                                                    client.ctx().status(401);
                                                    return;
                                                }
                                                sseManager.attach(client);
                                            });
                                    config.routes.get(
                                            "/health",
                                            ctx -> {
                                                var body =
                                                        new java.util.LinkedHashMap<
                                                                String, Object>();
                                                body.put("status", "ok");
                                                if (agentConnection != null) {
                                                    body.put("agent", agentConnection.status());
                                                }
                                                ctx.json(body);
                                            });
                                    agentRoutes.register(config.routes);
                                    workflowRoutes.register(config.routes);
                                    sessionRoutes.register(config.routes);
                                    workspaceRoutes.register(config.routes);
                                    templateRoutes.register(config.routes);
                                })
                        .start("127.0.0.1", port);
        log.info("Started Loom engine on port {}", port);
    }

    public void stop() {
        if (app != null) {
            app.stop();
        }
    }

    /** Returns true when neither the header nor the query-param matches the per-launch token. */
    private boolean isInvalidToken(String fromHeader, String fromQuery) {
        String provided = (fromHeader != null && !fromHeader.isBlank()) ? fromHeader : fromQuery;
        return provided == null || !expectedToken.equals(provided.strip());
    }
}
