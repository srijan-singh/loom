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
package com.loom.domain;

import lombok.Data;

import java.util.List;
import java.util.UUID;

@Data
public class AgentDefinition {

    private String id;
    private String name;
    private String roleDescription;

    /** Prompt-level limits and scope for the agent. Not enforced by Loom (D-018). */
    private String guardrails;

    /** Model id the coding agent should use, or null for the agent's own default. */
    private String model;

    /** Names of MCP servers, tools and skills the prompt suggests. Not enforced (D-018). */
    private List<String> suggestedTools;

    private long createdAt;
    private long updatedAt;

    public AgentDefinition() {
        this.id = UUID.randomUUID().toString();
    }
}
