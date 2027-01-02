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
package com.loom.engine.graph;

import java.util.Map;

import com.loom.engine.agent.ApprovalLevel;

/**
 * What the user fixed about a supervisor before the run: the workflow's {@code
 * metadata.supervisor}.
 *
 * @param scope what the supervisor has to supervise
 * @param guardrails rules it gives its workers and must enforce on their answers
 * @param privileges what workers may do without asking, in place of the workflow's auto-approve
 *     level; {@code null} leaves that level alone
 * @param verifyWorkers each worker checks its answer against the guardrails before handing it over
 * @param reviewDecisions each supervisor decision waits for the user to approve or override it
 */
public record SupervisorCharter(
        String scope,
        String guardrails,
        ApprovalLevel privileges,
        boolean verifyWorkers,
        boolean reviewDecisions) {

    public static final SupervisorCharter NONE =
            new SupervisorCharter(null, null, null, false, false);

    public static SupervisorCharter from(Map<String, Object> metadata) {
        Object raw = metadata == null ? null : metadata.get("supervisor");
        if (!(raw instanceof Map<?, ?> m)) {
            return NONE;
        }
        return new SupervisorCharter(
                text(m.get("scope")),
                text(m.get("guardrails")),
                m.get("privileges") == null ? null : ApprovalLevel.parse(m.get("privileges")),
                Boolean.TRUE.equals(m.get("verifyWorkers")),
                Boolean.TRUE.equals(m.get("reviewDecisions")));
    }

    private static String text(Object value) {
        return value instanceof String s && !s.isBlank() ? s.strip() : null;
    }
}
