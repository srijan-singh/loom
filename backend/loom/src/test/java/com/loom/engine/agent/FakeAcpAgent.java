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

import java.util.UUID;

import com.agentclientprotocol.sdk.agent.AcpAgent;
import com.agentclientprotocol.sdk.agent.transport.StdioAcpAgentTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema.InitializeResponse;
import com.agentclientprotocol.sdk.spec.AcpSchema.NewSessionResponse;
import com.agentclientprotocol.sdk.spec.AcpSchema.PromptResponse;

/**
 * A real ACP agent process for tests: speaks the protocol over stdio using the ACP SDK's agent
 * side. Launched as a subprocess by the backend under test, so the whole transport is exercised.
 *
 * <p>Mode (first CLI arg): {@code echo} answers {@code "ok: <prompt>"}; {@code silent} answers
 * nothing; {@code ask-permission} asks the client for permission and answers {@code allowed} or
 * {@code denied}.
 */
public final class FakeAcpAgent {

    private FakeAcpAgent() {}

    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0] : "echo";
        AcpAgent.sync(new StdioAcpAgentTransport())
                .initializeHandler(req -> InitializeResponse.ok())
                .newSessionHandler(
                        req -> new NewSessionResponse(UUID.randomUUID().toString(), null, null))
                .promptHandler(
                        (req, ctx) -> {
                            switch (mode) {
                                case "silent" -> {}
                                case "ask-permission" ->
                                        ctx.sendMessage(
                                                ctx.askPermission("run a tool")
                                                        ? "allowed"
                                                        : "denied");
                                default -> ctx.sendMessage("ok: " + req.text());
                            }
                            return PromptResponse.endTurn();
                        })
                .build()
                .run();
    }
}
