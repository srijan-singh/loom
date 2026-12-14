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

import lombok.Builder;
import lombok.Value;

import java.util.List;

/** Carries all information needed to open a new agent session on the backend. */
@Value
@Builder
public class AgentSessionRequest {

    /** Loom agent definition id (for logging / auditing). */
    private String agentId;

    /**
     * System prompt / skill content that describes what the agent should do. May be {@code null} if
     * no skill is attached to the agent.
     */
    private String skillContent;

    /**
     * MCP server ids the agent is allowed to call. The backend restricts tool access to servers in
     * this list.
     */
    private List<String> allowedMcpIds;

    /**
     * Absolute path of the git worktree allocated for this node execution, or {@code null} for
     * sequential (chain) nodes that share the main working directory.
     */
    private String worktreePath;
}
