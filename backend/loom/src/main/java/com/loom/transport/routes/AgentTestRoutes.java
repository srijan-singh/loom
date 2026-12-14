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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.fasterxml.jackson.databind.JsonNode;
import com.loom.engine.agent.AcpAgentBackend;
import com.loom.engine.agent.AgentBackendException;
import com.loom.engine.agent.AgentSessionRequest;
import com.loom.engine.agent.PermissionDecision;

/**
 * HTTP transport adapter for verifying the connected coding agent during onboarding.
 *
 * <p>Route table:
 *
 * <ul>
 *   <li>POST /agent/test — launch the agent over ACP, open a session in a scratch directory and
 *       send a one-shot prompt through the {@link com.loom.engine.agent.AgentBackend}. Succeeds
 *       only if the agent answers with text. Always 200; failures are reported as {@code
 *       {"ok":false,"error":..}}.
 * </ul>
 *
 * <p>The request body may carry {@code agentType} and {@code agentPath}; these override the values
 * the engine was launched with (the user picks an agent after the engine has already started).
 */
public class AgentTestRoutes {

    private static final String TEST_PROMPT = "Reply with the single word: ok";

    private final BiFunction<String, String, AcpAgentBackend> launcher;
    private final String defaultAgentType;
    private final String defaultAgentPath;

    /**
     * @param launcher creates a (not yet started) backend for an agent type and executable path
     * @param defaultAgentType {@code --agent-type} the engine was launched with, may be {@code
     *     null}
     * @param defaultAgentPath {@code --agent-path} the engine was launched with, may be {@code
     *     null}
     */
    public AgentTestRoutes(
            BiFunction<String, String, AcpAgentBackend> launcher,
            String defaultAgentType,
            String defaultAgentPath) {
        this.launcher = launcher;
        this.defaultAgentType = defaultAgentType;
        this.defaultAgentPath = defaultAgentPath;
    }

    public void register(JavalinDefaultRoutingApi router) {
        router.post(
                "/agent/test",
                ctx -> {
                    String type = defaultAgentType;
                    String path = defaultAgentPath;
                    if (!ctx.body().isBlank()) {
                        JsonNode body = ctx.bodyAsClass(JsonNode.class);
                        type = text(body, "agentType", type);
                        path = text(body, "agentPath", path);
                    }
                    if ((type == null || type.isBlank()) && (path == null || path.isBlank())) {
                        ctx.json(failure("agentType or agentPath is required"));
                        return;
                    }
                    ctx.json(test(type, path));
                });
    }

    private Map<String, Object> test(String type, String path) {
        Path scratch = null;
        try (AcpAgentBackend backend = launcher.apply(type, path)) {
            AcpSchema.Implementation info = backend.connect();
            scratch = Files.createTempDirectory("loom-agent-test-");
            String sessionId =
                    backend.createSession(
                            AgentSessionRequest.builder()
                                    .agentId("onboarding-test")
                                    .allowedMcpIds(List.of())
                                    .worktreePath(scratch.toString())
                                    .build());

            AtomicInteger answerChars = new AtomicInteger();
            AtomicReference<String> error = new AtomicReference<>();
            backend.sendPrompt(
                    sessionId,
                    TEST_PROMPT,
                    event -> {
                        switch (event.getType()) {
                            case TOKEN -> answerChars.addAndGet(event.getToken().length());
                            case PERMISSION_REQUEST ->
                                    // Nobody is here to approve tools during a connection test.
                                    backend.getPermissionStore()
                                            .resolve(event.getRequestId(), PermissionDecision.DENY);
                            case SESSION_END_ERROR -> error.set(event.getErrorMessage());
                            default -> {}
                        }
                    });
            if (error.get() != null) {
                return failure(error.get());
            }
            if (answerChars.get() == 0) {
                return failure("The agent returned an empty answer");
            }
            return Map.of("ok", true, "version", describe(info));
        } catch (AgentBackendException | IllegalArgumentException | IOException e) {
            return failure(e.getMessage());
        } finally {
            deleteQuietly(scratch);
        }
    }

    private static String describe(AcpSchema.Implementation info) {
        if (info == null || info.name() == null) {
            return "unknown";
        }
        return info.version() == null ? info.name() : info.name() + " " + info.version();
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try {
            Files.deleteIfExists(dir);
        } catch (IOException ignored) {
            // The agent may have left files behind; the OS temp cleaner owns them.
        }
    }

    private static String text(JsonNode body, String field, String fallback) {
        JsonNode node = body.get(field);
        return (node != null && node.isTextual() && !node.asText().isBlank())
                ? node.asText()
                : fallback;
    }

    private static Map<String, Object> failure(String message) {
        return Map.of("ok", false, "error", message == null ? "Agent test failed" : message);
    }
}
