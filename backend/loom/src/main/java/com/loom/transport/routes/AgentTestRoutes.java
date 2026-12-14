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
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * HTTP transport adapter for verifying the connected coding agent during onboarding.
 *
 * <p>Route table:
 *
 * <ul>
 *   <li>POST /agent/test — run {@code <agent> --version}. Always 200; failures are reported as
 *       {@code {"ok":false,"error":..}}.
 * </ul>
 *
 * <p>This only proves the executable runs. A prompt round trip (sign-in check) needs a real {@code
 * AgentBackend} adapter and is out of scope here.
 *
 * <p>The request body may carry {@code agentType} and {@code agentPath}; these override the values
 * the engine was launched with (the user picks an agent after the engine has already started).
 */
public class AgentTestRoutes {

    private static final long VERSION_TIMEOUT_SECONDS = 10;

    private final String defaultAgentType;
    private final String defaultAgentPath;

    /**
     * @param defaultAgentType {@code --agent-type} the engine was launched with, may be {@code
     *     null}
     * @param defaultAgentPath {@code --agent-path} the engine was launched with, may be {@code
     *     null}
     */
    public AgentTestRoutes(String defaultAgentType, String defaultAgentPath) {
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
                    String binary = (path != null && !path.isBlank()) ? path : type;
                    if (binary == null || binary.isBlank()) {
                        ctx.json(failure("agentType or agentPath is required"));
                        return;
                    }
                    ctx.json(test(binary));
                });
    }

    private Map<String, Object> test(String binary) {
        String version;
        try {
            version = probeVersion(binary);
        } catch (IOException e) {
            return failure("Could not run " + binary + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failure("Interrupted while probing " + binary);
        }
        if (version == null) {
            return failure(binary + " --version failed or timed out");
        }

        return Map.of("ok", true, "version", version);
    }

    /**
     * Runs {@code <binary> --version}; returns the first output line, or {@code null} on failure.
     */
    private String probeVersion(String binary) throws IOException, InterruptedException {
        Process process =
                new ProcessBuilder(List.of(binary, "--version")).redirectErrorStream(true).start();
        if (!process.waitFor(VERSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return null;
        }
        if (process.exitValue() != 0) {
            return null;
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String first =
                output.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("");
        return first.isEmpty() ? "unknown" : first;
    }

    private static String text(JsonNode body, String field, String fallback) {
        JsonNode node = body.get(field);
        return (node != null && node.isTextual() && !node.asText().isBlank())
                ? node.asText()
                : fallback;
    }

    private static Map<String, Object> failure(String message) {
        return Map.of("ok", false, "error", message);
    }
}
