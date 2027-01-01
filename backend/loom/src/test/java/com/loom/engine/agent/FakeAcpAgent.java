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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.agentclientprotocol.sdk.agent.AcpAgent;
import com.agentclientprotocol.sdk.agent.SyncPromptContext;
import com.agentclientprotocol.sdk.agent.transport.StdioAcpAgentTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema.InitializeResponse;
import com.agentclientprotocol.sdk.spec.AcpSchema.NewSessionResponse;
import com.agentclientprotocol.sdk.spec.AcpSchema.PermissionOption;
import com.agentclientprotocol.sdk.spec.AcpSchema.PermissionOptionKind;
import com.agentclientprotocol.sdk.spec.AcpSchema.PermissionSelected;
import com.agentclientprotocol.sdk.spec.AcpSchema.PromptResponse;
import com.agentclientprotocol.sdk.spec.AcpSchema.RequestPermissionRequest;
import com.agentclientprotocol.sdk.spec.AcpSchema.TextContent;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCall;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallContentBlock;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallLocation;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallStatus;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallUpdate;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallUpdateNotification;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolKind;

/**
 * A real ACP agent process for tests: speaks the protocol over stdio using the ACP SDK's agent
 * side. Launched as a subprocess by the backend under test, so the whole transport is exercised.
 *
 * <p>Mode (first CLI arg):
 *
 * <ul>
 *   <li>{@code echo} answers {@code "ok: <prompt>"}
 *   <li>{@code silent} answers nothing; {@code blank} answers whitespace only
 *   <li>{@code ask-permission} asks for permission, answers {@code allowed} or {@code denied}
 *   <li>{@code permission-outcome} offers allow and reject options, answers the raw outcome: {@code
 *       selected:<optionId>} or {@code cancelled}
 *   <li>{@code permission-after-call} announces a tool call of kind execute, then asks for
 *       permission for it as kind other (as OpenCode does for access outside the worktree)
 *   <li>{@code permission-write:<path>} asks to edit {@code <path>} (no location when empty) and
 *       answers the raw outcome like {@code permission-outcome}
 *   <li>{@code deny-required} asks for permission and fails the turn if it is approved
 *   <li>{@code tool} runs one tool call whose completion update omits the tool name and rawOutput
 *   <li>{@code exit-on-prompt} dies as soon as a prompt arrives
 * </ul>
 */
public final class FakeAcpAgent {

    private FakeAcpAgent() {}

    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0] : "echo";
        String writePath = mode.startsWith("permission-write:") ? mode.substring(17) : null;
        AcpAgent.sync(new StdioAcpAgentTransport())
                .initializeHandler(req -> InitializeResponse.ok())
                .newSessionHandler(
                        req -> new NewSessionResponse(UUID.randomUUID().toString(), null, null))
                .promptHandler(
                        (req, ctx) -> {
                            if (writePath != null) {
                                ctx.sendMessage(
                                        outcome(
                                                ctx,
                                                ToolKind.EDIT,
                                                writePath.isEmpty()
                                                        ? null
                                                        : List.of(
                                                                new ToolCallLocation(
                                                                        writePath, null))));
                                return PromptResponse.endTurn();
                            }
                            switch (mode) {
                                case "silent" -> {}
                                case "blank" -> ctx.sendMessage("  \n");
                                case "ask-permission" ->
                                        ctx.sendMessage(
                                                ctx.askPermission("run a tool")
                                                        ? "allowed"
                                                        : "denied");
                                case "permission-outcome" ->
                                        ctx.sendMessage(outcome(ctx, ToolKind.EXECUTE));
                                case "permission-after-call" -> {
                                    announceTool(ctx);
                                    ctx.sendMessage(outcome(ctx, ToolKind.OTHER));
                                }
                                case "deny-required" -> {
                                    if (ctx.askPermission("run a tool")) {
                                        throw new IllegalStateException("permission was approved");
                                    }
                                    ctx.sendMessage("denied");
                                }
                                case "tool" -> runTool(ctx);
                                case "exit-on-prompt" -> Runtime.getRuntime().halt(3);
                                default -> ctx.sendMessage("ok: " + req.text());
                            }
                            return PromptResponse.endTurn();
                        })
                .build()
                .run();
    }

    private static String outcome(SyncPromptContext ctx, ToolKind kind) {
        return outcome(ctx, kind, null);
    }

    private static String outcome(
            SyncPromptContext ctx, ToolKind kind, List<ToolCallLocation> locations) {
        var response =
                ctx.client()
                        .requestPermission(
                                new RequestPermissionRequest(
                                        ctx.getSessionId(),
                                        new ToolCallUpdate(
                                                "perm-1",
                                                "run a tool",
                                                null,
                                                kind,
                                                ToolCallStatus.PENDING,
                                                null,
                                                locations,
                                                null,
                                                null,
                                                null),
                                        List.of(
                                                new PermissionOption(
                                                        "allow",
                                                        "Allow",
                                                        PermissionOptionKind.ALLOW_ONCE),
                                                new PermissionOption(
                                                        "reject",
                                                        "Reject",
                                                        PermissionOptionKind.REJECT_ONCE))));
        return response.outcome() instanceof PermissionSelected selected
                ? "selected:" + selected.optionId()
                : "cancelled";
    }

    private static void announceTool(SyncPromptContext ctx) {
        ctx.sendSessionUpdate(
                new ToolCall(
                        "tool_call",
                        "perm-1",
                        "run a tool",
                        "bash",
                        ToolKind.EXECUTE,
                        ToolCallStatus.PENDING,
                        null,
                        null,
                        Map.of("command", "ls"),
                        null,
                        null));
    }

    private static void runTool(SyncPromptContext ctx) {
        ctx.sendSessionUpdate(
                new ToolCall(
                        "tool_call",
                        "call-1",
                        "Run ls",
                        "bash",
                        ToolKind.EXECUTE,
                        ToolCallStatus.IN_PROGRESS,
                        null,
                        null,
                        Map.of("command", "ls"),
                        null,
                        null));
        ctx.sendSessionUpdate(
                new ToolCallUpdateNotification(
                        "tool_call_update",
                        "call-1",
                        "Ran ls",
                        null,
                        null,
                        ToolCallStatus.COMPLETED,
                        List.of(new ToolCallContentBlock("content", new TextContent("a.txt"))),
                        null,
                        null,
                        null,
                        null));
    }
}
