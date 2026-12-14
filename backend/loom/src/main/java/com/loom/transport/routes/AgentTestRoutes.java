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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
 *   <li>POST /agent/test — run {@code <agent> --version}, then send a one-shot prompt through the
 *       agent's own non-interactive CLI ({@code opencode run}, {@code claude -p}, {@code codex
 *       exec}) and require a non-empty answer. Always 200; failures are reported as {@code
 *       {"ok":false,"error":..}}.
 * </ul>
 *
 * <p>The prompt round trip proves the agent is installed, signed in and can reach its model. For
 * agent types without a known one-shot invocation only the version check is performed.
 *
 * <p>The request body may carry {@code agentType} and {@code agentPath}; these override the values
 * the engine was launched with (the user picks an agent after the engine has already started).
 */
public class AgentTestRoutes {

    private static final String TEST_PROMPT = "Reply with the single word: ok";
    private static final long VERSION_TIMEOUT_SECONDS = 10;

    /** Generous: a local model may need to load into memory on the first prompt. */
    private static final long PROMPT_TIMEOUT_SECONDS = 180;

    private static final int MAX_ERROR_CHARS = 500;

    /** One-shot, non-interactive CLI arguments (before the prompt) per agent type. */
    private static final Map<String, List<String>> ONE_SHOT_ARGS =
            Map.of(
                    "opencode", List.of("run"),
                    "claude", List.of("-p"),
                    "codex", List.of("exec"));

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
                    ctx.json(test(type, binary));
                });
    }

    private Map<String, Object> test(String type, String binary) {
        try {
            Result version = run(List.of(binary, "--version"), VERSION_TIMEOUT_SECONDS);
            if (version.error != null) {
                return failure(binary + " --version: " + version.error);
            }
            String versionLine = firstLine(version.output);

            List<String> oneShot = type == null ? null : ONE_SHOT_ARGS.get(type);
            if (oneShot != null) {
                List<String> command = new ArrayList<>();
                command.add(binary);
                command.addAll(oneShot);
                command.add(TEST_PROMPT);
                Result prompt = run(command, PROMPT_TIMEOUT_SECONDS);
                if (prompt.error != null) {
                    return failure(prompt.error);
                }
                if (prompt.output.isBlank()) {
                    return failure("The agent returned an empty answer");
                }
            }
            return Map.of("ok", true, "version", versionLine);
        } catch (IOException e) {
            return failure("Could not run " + binary + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failure("Interrupted while testing " + binary);
        }
    }

    /** Output of a finished command, or {@code error} when it failed or timed out. */
    private record Result(String output, String error) {}

    private static Result run(List<String> command, long timeoutSeconds)
            throws IOException, InterruptedException {
        // Output goes to a file rather than a pipe so a chatty agent can never block on a full
        // pipe buffer while we wait for it to exit.
        Path out = Files.createTempFile("loom-agent-test-", ".out");
        try {
            Process process =
                    new ProcessBuilder(command)
                            .redirectErrorStream(true)
                            .redirectOutput(out.toFile())
                            .start();
            process.getOutputStream().close();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new Result("", "timed out after " + timeoutSeconds + "s");
            }
            String output = Files.readString(out, StandardCharsets.UTF_8).strip();
            if (process.exitValue() != 0) {
                String tail =
                        output.length() > MAX_ERROR_CHARS
                                ? output.substring(output.length() - MAX_ERROR_CHARS)
                                : output;
                return new Result(output, "exited with code " + process.exitValue() + ": " + tail);
            }
            return new Result(output, null);
        } finally {
            Files.deleteIfExists(out);
        }
    }

    private static String firstLine(String output) {
        return output.lines()
                .map(String::strip)
                .filter(l -> !l.isEmpty())
                .findFirst()
                .orElse("unknown");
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
