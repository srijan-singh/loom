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

import java.util.UUID;

@Data
public class AgentExecution {

    private String id;
    private String sessionId;
    private String nodeId;
    private String agentDefinitionId;
    private AgentExecutionStatus status;
    private String inputContext;
    private String output;
    private String report;
    private long startedAt;
    private Long completedAt;

    /**
     * Opaque session id assigned by the {@link com.loom.engine.agent.AgentBackend}. Used for crash
     * recovery.
     */
    private String backendSessionId;

    /** Absolute path of the git worktree for this execution, or {@code null} for chain nodes. */
    private String worktreePath;

    public AgentExecution() {
        this.id = UUID.randomUUID().toString();
    }
}
