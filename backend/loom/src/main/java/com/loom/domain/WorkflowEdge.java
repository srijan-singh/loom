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

@Data
public class WorkflowEdge {

    private String id;
    private String fromNodeId;
    private String toNodeId;
    private EdgeCondition condition;

    /** Format the target node expects its input in; the source node is told to produce it. */
    private String contract;

    /** Before the source's session ends, it checks its result against {@link #contract}. */
    private boolean verifyContract;
}
