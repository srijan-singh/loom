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
public class Session {

    private String id;
    private String workspaceId;
    private String workflowDefinitionId;
    private SessionStatus status;
    private long startedAt;
    private Long completedAt;

    /** Git branch holding the work the session's agents did; {@code null} when there is none. */
    private String branch;

    /** Position among the workspace's sessions, counted from 1 in creation order; never reused. */
    private Integer number;

    /** Name the user gave the session; {@code null} until renamed. */
    private String name;

    public Session() {
        this.id = UUID.randomUUID().toString();
    }
}
