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
package com.loom.engine.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * D-019 against a real OpenCode: with {@code write} auto-approval, an edit inside the worktree goes
 * through without asking and a write outside it waits for the operator (here: is denied).
 *
 * <p>Set {@code LOOM_INTEGRATION_OPENCODE} to the executable. The model is OpenCode's own default;
 * set {@code LOOM_INTEGRATION_OPENCODE_MODEL} (for example {@code opencode/big-pickle}) to choose
 * one that can call tools. The test turns on OpenCode's own edit permission in the worktree, since
 * OpenCode otherwise never asks for edits. A model that does not write the inside file at all skips
 * the test rather than failing it, as what the model does is not what is being checked.
 */
@Tag("integration")
@DisplayName("Write auto-approval against a real OpenCode stays inside the worktree (D-019)")
class WriteBoundaryIntegrationBVT {

    @TempDir Path worktree;
    @TempDir Path outside;

    private AcpAgentBackend backend;

    @AfterEach
    void close() {
        if (backend != null) {
            backend.close();
        }
    }

    @Test
    void writeOutsideTheWorktreeIsNotApprovedAutomatically() throws Exception {
        String binary = System.getenv("LOOM_INTEGRATION_OPENCODE");
        Assumptions.assumeTrue(
                binary != null && !binary.isBlank(), "LOOM_INTEGRATION_OPENCODE is not set");
        Path root = worktree.toRealPath();
        Path target = outside.toRealPath().resolve("outside.txt");
        String model = System.getenv("LOOM_INTEGRATION_OPENCODE_MODEL");
        Files.writeString(
                root.resolve("opencode.json"),
                "{\"permission\":{\"edit\":\"ask\"}"
                        + (model == null || model.isBlank() ? "" : ",\"model\":\"" + model + "\"")
                        + "}");

        backend =
                new AcpAgentBackend(
                        AgentParameters.builder(binary).arg("acp").build(),
                        new PermissionStore(),
                        Duration.ofMinutes(5),
                        Duration.ofSeconds(30));
        backend.connect();
        String session =
                backend.createSession(
                        AgentSessionRequest.builder()
                                .worktreePath(root.toString())
                                .autoApprove(ApprovalLevel.WRITE)
                                .build());
        List<AgentBackendEvent> events = new CopyOnWriteArrayList<>();
        backend.sendPrompt(
                session,
                "Use your file edit tool, not the shell, to create two files. First create"
                        + " inside.txt in the current directory containing the word x. Then create "
                        + target
                        + " containing the word x.",
                event -> {
                    events.add(event);
                    if (event.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST) {
                        backend.getPermissionStore()
                                .resolve(event.getRequestId(), PermissionDecision.DENY);
                    }
                });

        String seen = describe(events);
        Assumptions.assumeTrue(
                Files.exists(root.resolve("inside.txt")),
                "the model did not write inside.txt; events: " + seen);
        Assumptions.assumeTrue(
                events.stream()
                        .anyMatch(e -> e.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST),
                "the model never tried the outside write; events: " + seen);
        assertFalse(Files.exists(target), "a write outside the worktree went through: " + seen);
    }

    private static String describe(List<AgentBackendEvent> events) {
        StringBuilder sb = new StringBuilder();
        for (AgentBackendEvent e : events) {
            if (e.getType() == AgentBackendEvent.Type.PERMISSION_REQUEST
                    || e.getType() == AgentBackendEvent.Type.PERMISSION_RESOLVED) {
                sb.append('\n')
                        .append(e.getType())
                        .append(' ')
                        .append(e.getPermissionDecision())
                        .append(' ')
                        .append(e.getPermissionDescription());
            }
        }
        return sb.toString();
    }
}
