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
package com.loom.engine.executor;

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.SessionMessage;
import com.loom.engine.graph.SupervisorResponse;
import com.loom.event.EventType;
import com.loom.event.WorkflowEvent;
import com.loom.storage.repository.SessionMessageRepository;
import com.loom.transport.SSEManager;

/**
 * Where the user meets a running supervisor: the log of what it, its workers and the user said, the
 * user's notes to it, and (when the workflow asks for it) the hold on each decision until the user
 * approves or overrides it.
 */
@Slf4j
public class SupervisorDesk {

    private final SessionMessageRepository messages;
    private final SSEManager sseManager;
    private final ObjectMapper mapper = new ObjectMapper();

    /** Sessions whose supervisor is running: only these take notes and decisions. */
    private final Set<String> open = ConcurrentHashMap.newKeySet();

    private final Map<String, Queue<String>> notes = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Optional<SupervisorResponse>>> holds =
            new ConcurrentHashMap<>();

    /** {@code messages} may be {@code null}: entries are then only broadcast, not stored. */
    public SupervisorDesk(SessionMessageRepository messages, SSEManager sseManager) {
        this.messages = messages;
        this.sseManager = sseManager;
    }

    public void begin(String sessionId) {
        open.add(sessionId);
    }

    public void end(String sessionId) {
        open.remove(sessionId);
        notes.remove(sessionId);
        holds.remove(sessionId);
    }

    /** Adds an entry to the session's log, stores it and tells the clients. */
    public SessionMessage post(
            String sessionId, String sender, String recipient, String kind, String text) {
        SessionMessage m = new SessionMessage();
        m.setSessionId(sessionId);
        m.setSender(sender);
        m.setRecipient(recipient);
        m.setKind(kind);
        m.setText(text);
        try {
            if (messages != null) {
                messages.save(m);
            }
            sseManager.broadcast(
                    WorkflowEvent.builder()
                            .eventType(EventType.SUPERVISOR_MESSAGE)
                            .sessionId(sessionId)
                            .data(mapper.valueToTree(m))
                            .build());
        } catch (RuntimeException e) {
            // A log that cannot be written must not stop the run.
            log.error("Failed to log {} for session={}", kind, sessionId, e);
        }
        return m;
    }

    /** The user speaks to the supervisor; empty if no supervisor is running for the session. */
    public Optional<SessionMessage> note(String sessionId, String text) {
        if (!open.contains(sessionId)) {
            return Optional.empty();
        }
        notes.computeIfAbsent(sessionId, k -> new ConcurrentLinkedQueue<>()).add(text);
        return Optional.of(post(sessionId, "user", "supervisor", "note", text));
    }

    /** The notes the user has sent since the last call, oldest first. */
    public List<String> takeNotes(String sessionId) {
        List<String> taken = new ArrayList<>();
        Queue<String> queue = notes.get(sessionId);
        for (String n = queue == null ? null : queue.poll(); n != null; n = queue.poll()) {
            taken.add(n);
        }
        return taken;
    }

    /**
     * Holds {@code proposed} until the user answers it.
     *
     * @return the decision that replaces it, or empty if the user approved it
     * @throws InterruptedException if the session is cancelled meanwhile
     */
    public Optional<SupervisorResponse> review(
            String sessionId, String supervisorId, SupervisorResponse proposed)
            throws InterruptedException {
        CompletableFuture<Optional<SupervisorResponse>> hold = new CompletableFuture<>();
        holds.put(sessionId, hold);
        post(sessionId, supervisorId, "user", "review", describe(proposed));
        try {
            return hold.get();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } finally {
            holds.remove(sessionId, hold);
        }
    }

    /**
     * The user answers the held decision: {@code null} approves it, anything else replaces it.
     *
     * @return {@code false} if no decision is being held
     */
    public boolean decide(String sessionId, SupervisorResponse replacement) {
        CompletableFuture<Optional<SupervisorResponse>> hold = holds.get(sessionId);
        if (hold == null || !hold.complete(Optional.ofNullable(replacement))) {
            return false;
        }
        post(
                sessionId,
                "user",
                "supervisor",
                replacement == null ? "approved" : "override",
                replacement == null ? "Approved." : describe(replacement));
        return true;
    }

    /** A decision in words, for the log. */
    public static String describe(SupervisorResponse r) {
        String message =
                r.getMessage() == null || r.getMessage().isBlank() ? "" : ": " + r.getMessage();
        if (r.isDone()) {
            return "Goal met, finish" + message;
        }
        return "Dispatch to "
                + (r.getDispatchTo() == null ? List.of() : r.getDispatchTo())
                + message;
    }
}
