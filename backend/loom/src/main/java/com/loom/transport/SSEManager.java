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
package com.loom.transport;

import io.javalin.http.sse.SseClient;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;

@Slf4j
public class SSEManager {

    private final List<SseClient> clients = new CopyOnWriteArrayList<>();
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Guards {@link #pendingPermissionRequests} together with delivery of permission events and the
     * attach-time snapshot, so a snapshot never contains a request whose resolution was already
     * delivered, and no client misses a change made while it attaches.
     */
    private final Object permissionLock = new Object();

    /** Permission requests announced but not yet resolved, oldest first, by request id. */
    private final Map<String, WorkflowEvent> pendingPermissionRequests = new LinkedHashMap<>();

    /**
     * Called by Javalin when a new client connects to /events. The client first receives an {@link
     * EventType#AGENT_PERMISSIONS_SYNC} listing every pending permission request, so it can both
     * pick up requests it missed and drop ones resolved while it was disconnected.
     */
    public void attach(SseClient client) {
        synchronized (permissionLock) {
            clients.add(client);
            try {
                client.sendEvent("message", permissionSnapshot());
            } catch (Exception e) {
                log.warn("Failed to send permission snapshot: {}", e.getMessage());
            }
        }

        client.onClose(
                () -> {
                    clients.remove(client);
                    log.info("Client disconnected. {} clients remaining", getClientCount());
                });
        // A failed snapshot write closes the client before onClose is registered above, so its
        // callback never runs; later sends skip a terminated client and never evict it.
        if (client.terminated()) {
            clients.remove(client);
        }

        log.info("Client connected. {} total clients", getClientCount());

        // Keep the SSE connection open until the client disconnects or
        // close() is called explicitly. Without this, Javalin closes the
        // response as soon as the handler returns.
        client.keepAlive();
    }

    /** Send a WorkflowEvent to ALL connected clients */
    public void broadcast(WorkflowEvent event) {
        // Serialize the event to JSON string
        String eventMessage;
        try {
            // convert event to JSON string
            eventMessage = mapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize event: {}", event, e);
            return; // Skip broadcasting this event
        }
        if (isPermissionEvent(event)) {
            synchronized (permissionLock) {
                trackPermissionRequest(event);
                send(eventMessage);
            }
        } else {
            send(eventMessage);
        }
    }

    private void send(String eventMessage) {
        // Track failed clients
        List<SseClient> failedClients = new ArrayList<>();

        // Send data to all client
        clients.forEach(
                client -> {
                    try {
                        client.sendEvent("message", eventMessage);
                    } catch (Exception e) {
                        log.warn("Failed to send event to client: {}", e.getMessage());
                        failedClients.add(client);
                    }
                });

        // Remove failed clients
        if (!failedClients.isEmpty()) {
            clients.removeAll(failedClients);
            log.info(
                    "Removed {} disconnected clients. {} remaining",
                    failedClients.size(),
                    getClientCount());
        }
    }

    private static boolean isPermissionEvent(WorkflowEvent event) {
        return event.getData() != null
                && event.getData().hasNonNull("requestId")
                && (EventType.AGENT_PERMISSION_REQUEST.equals(event.getEventType())
                        || EventType.AGENT_PERMISSION_RESOLVED.equals(event.getEventType()));
    }

    /** Must be called with {@link #permissionLock} held. */
    private void trackPermissionRequest(WorkflowEvent event) {
        String requestId = event.getData().get("requestId").asText();
        if (EventType.AGENT_PERMISSION_REQUEST.equals(event.getEventType())) {
            pendingPermissionRequests.put(requestId, event);
        } else {
            pendingPermissionRequests.remove(requestId);
        }
    }

    /** Must be called with {@link #permissionLock} held. */
    private String permissionSnapshot() throws JsonProcessingException {
        ArrayNode requests = mapper.createArrayNode();
        for (WorkflowEvent request : pendingPermissionRequests.values()) {
            JsonNode data = request.getData();
            ObjectNode entry = requests.addObject();
            entry.put("sessionId", request.getSessionId());
            entry.put("requestId", data.get("requestId").asText());
            entry.put("nodeId", data.path("nodeId").asText(null));
            entry.put("description", data.path("description").asText(null));
        }
        ObjectNode data = mapper.createObjectNode();
        data.set("requests", requests);
        return mapper.writeValueAsString(
                WorkflowEvent.builder()
                        .eventType(EventType.AGENT_PERMISSIONS_SYNC)
                        .data(data)
                        .build());
    }

    /**
     * Whether {@code requestId} is a pending permission request announced for {@code sessionId}.
     */
    public boolean isPermissionPendingFor(String sessionId, String requestId) {
        synchronized (permissionLock) {
            WorkflowEvent request = pendingPermissionRequests.get(requestId);
            return request != null && sessionId.equals(request.getSessionId());
        }
    }

    /** Get current connection count */
    public int getClientCount() {
        return clients.size();
    }
}
