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

import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;

/**
 * Translates raw {@link AgentBackendEvent} instances emitted by an {@link AgentBackend} into the
 * Loom SSE event model ({@link WorkflowEvent}).
 *
 * <p>Mapping table:
 *
 * <table>
 *   <tr><th>Backend event</th><th>Loom SSE event</th></tr>
 *   <tr><td>TOKEN</td><td>{@link EventType#AGENT_TOKEN}</td></tr>
 *   <tr><td>TOOL_CALL</td><td>{@link EventType#AGENT_TOOL_CALL}</td></tr>
 *   <tr><td>TOOL_RESULT</td><td>{@link EventType#AGENT_TOOL_RESULT}</td></tr>
 *   <tr><td>PERMISSION_REQUEST</td><td>{@link EventType#AGENT_PERMISSION_REQUEST}</td></tr>
 *   <tr><td>PERMISSION_RESOLVED</td><td>{@link EventType#AGENT_PERMISSION_RESOLVED}</td></tr>
 *   <tr><td>SESSION_END_SUCCESS</td><td>contributes to NODE_COMPLETED (not emitted here)</td></tr>
 *   <tr><td>SESSION_END_ERROR</td><td>contributes to NODE_FAILED (not emitted here)</td></tr>
 * </table>
 *
 * <p>Unknown event types are logged and dropped; they never cause a crash.
 */
@Slf4j
public class EventTranslator {

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Translates one raw backend event into a {@link WorkflowEvent} ready for SSE broadcast.
     *
     * <p>Returns {@code null} for event types that do not map to a standalone SSE event (i.e.,
     * {@link AgentBackendEvent.Type#SESSION_END_SUCCESS} and {@link
     * AgentBackendEvent.Type#SESSION_END_ERROR} — these contribute to NODE_COMPLETED / NODE_FAILED,
     * which the caller is responsible for emitting).
     *
     * @param rawEvent the raw event from the backend
     * @param nodeId the workflow node id executing this session
     * @param sessionId the Loom session id
     * @return a {@link WorkflowEvent} to broadcast, or {@code null} if the event has no direct SSE
     *     mapping
     */
    public WorkflowEvent translate(AgentBackendEvent rawEvent, String nodeId, String sessionId) {
        if (rawEvent == null) {
            log.warn("EventTranslator.translate called with null event, nodeId={}", nodeId);
            return null;
        }

        Map<String, Object> data = new HashMap<>();
        data.put("nodeId", nodeId);

        EventType eventType;
        switch (rawEvent.getType()) {
            case TOKEN:
                data.put("token", rawEvent.getToken());
                eventType = EventType.AGENT_TOKEN;
                break;

            case TOOL_CALL:
                data.put("toolName", rawEvent.getToolName());
                data.put(
                        "toolInput",
                        rawEvent.getToolInput() != null ? rawEvent.getToolInput() : Map.of());
                eventType = EventType.AGENT_TOOL_CALL;
                break;

            case TOOL_RESULT:
                data.put("toolName", rawEvent.getToolName());
                data.put("result", rawEvent.getToolResult());
                eventType = EventType.AGENT_TOOL_RESULT;
                break;

            case PERMISSION_REQUEST:
                data.put("requestId", rawEvent.getRequestId());
                data.put("description", rawEvent.getPermissionDescription());
                eventType = EventType.AGENT_PERMISSION_REQUEST;
                break;

            case PERMISSION_RESOLVED:
                data.put("requestId", rawEvent.getRequestId());
                data.put("decision", rawEvent.getPermissionDecision());
                if (rawEvent.getPermissionDescription() != null) {
                    data.put("description", rawEvent.getPermissionDescription());
                }
                eventType = EventType.AGENT_PERMISSION_RESOLVED;
                break;

            case SESSION_END_SUCCESS:
            case SESSION_END_ERROR:
                // These are terminal signals; callers emit NODE_COMPLETED / NODE_FAILED themselves.
                return null;

            default:
                log.warn(
                        "EventTranslator: unknown backend event type '{}' for session={} node={} — dropped",
                        rawEvent.getType(),
                        sessionId,
                        nodeId);
                return null;
        }

        return WorkflowEvent.builder()
                .eventType(eventType)
                .sessionId(sessionId)
                .data(mapper.valueToTree(data))
                .build();
    }
}
