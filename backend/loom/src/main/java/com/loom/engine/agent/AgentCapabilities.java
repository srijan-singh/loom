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

/**
 * Live capability snapshot reported by the connected coding agent for {@code GET
 * /agent/capabilities}. Never persisted.
 */
public record AgentCapabilities(
        String agent, String source, List<McpServer> mcpServers, List<Command> commands) {

    public AgentCapabilities {
        agent = agent == null || agent.isBlank() ? "unknown" : agent;
        source = source == null || source.isBlank() ? "unknown" : source;
        mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
        commands = commands == null ? List.of() : List.copyOf(commands);
    }

    public static AgentCapabilities unknown(String agent) {
        return new AgentCapabilities(agent, "unknown", List.of(), List.of());
    }

    public record McpServer(String name, String status) {}

    public record Command(String name, String description) {}
}
