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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic stand-in for offline tests that go through the {@link AgentBackend} port.
 *
 * <p>Default behaviour (no configuration):
 *
 * <ul>
 *   <li>{@link #createSession} returns a deterministic fake session id: {@code
 *       mock-session-<counter>}
 *   <li>{@link #sendPrompt} emits a short fixed token sequence, then {@code SESSION_END_SUCCESS}
 *   <li>{@link #abort} marks the session as cancelled; subsequent sendPrompt calls for that id emit
 *       {@code SESSION_END_ERROR} immediately
 * </ul>
 *
 * <p>Test customisation hooks:
 *
 * <ul>
 *   <li>{@link #setEventSequence(List)} — replace the default token list with a custom event
 *       sequence (tool calls, permission requests, etc.)
 *   <li>{@link #failOnSessionId(String)} — make {@link #sendPrompt} emit {@code SESSION_END_ERROR}
 *       for a specific session id
 * </ul>
 */
@Slf4j
public class MockAgentBackend implements AgentBackend {

    private static final List<AgentBackendEvent> DEFAULT_EVENTS;

    static {
        List<AgentBackendEvent> defaults = new ArrayList<>();
        for (String tok :
                List.of("Hello", "!", " I", " am", " Loom", "'s", " mock", " agent", ".")) {
            defaults.add(AgentBackendEvent.token(tok));
        }
        defaults.add(AgentBackendEvent.sessionEndSuccess());
        DEFAULT_EVENTS = Collections.unmodifiableList(defaults);
    }

    private final AtomicInteger counter = new AtomicInteger(0);

    /** Session ids that should immediately emit SESSION_END_ERROR from sendPrompt. */
    private final Set<String> sessionsThatFail = ConcurrentHashMap.newKeySet();

    /** Session ids that have been aborted. */
    private final Set<String> abortedSessions = ConcurrentHashMap.newKeySet();

    /** Persisted (sessionId → worktreePath) for crash-recovery assertions. */
    private final Map<String, String> persistedExecutions = new ConcurrentHashMap<>();

    private volatile List<AgentBackendEvent> eventSequence = DEFAULT_EVENTS;
    private volatile AgentCapabilities capabilities = AgentCapabilities.unknown("mock");

    // ── configuration hooks ───────────────────────────────────────────────────

    /**
     * Replace the default event sequence that {@link #sendPrompt} emits. The sequence must end with
     * either {@link AgentBackendEvent#sessionEndSuccess()} or {@link
     * AgentBackendEvent#sessionEndError(String)}; if it does not, a {@code SESSION_END_SUCCESS} is
     * appended automatically.
     *
     * @param events the ordered sequence to emit; must not be null or empty
     */
    public void setEventSequence(List<AgentBackendEvent> events) {
        if (events == null || events.isEmpty()) {
            throw new IllegalArgumentException("event sequence must not be null or empty");
        }
        this.eventSequence = Collections.unmodifiableList(new ArrayList<>(events));
    }

    /**
     * Causes {@link #sendPrompt} to emit {@link AgentBackendEvent#sessionEndError(String)} for the
     * given session id, simulating a backend failure.
     *
     * @param sessionId the session id that should fail
     */
    public void failOnSessionId(String sessionId) {
        sessionsThatFail.add(sessionId);
    }

    /** Configures the live capabilities returned by {@link #capabilities()}. */
    public void setCapabilities(AgentCapabilities capabilities) {
        this.capabilities = capabilities != null ? capabilities : AgentCapabilities.unknown("mock");
    }

    // ── AgentBackend impl ─────────────────────────────────────────────────────

    @Override
    public String createSession(AgentSessionRequest request) throws AgentBackendException {
        String id = "mock-session-" + counter.incrementAndGet();
        log.info("MockAgentBackend.createSession agentId={} → {}", request.getAgentId(), id);
        return id;
    }

    @Override
    public void sendPrompt(String sessionId, String prompt, AgentEventSubscriber subscriber) {
        log.info("MockAgentBackend.sendPrompt sessionId={} prompt={}", sessionId, prompt);

        if (abortedSessions.contains(sessionId)) {
            subscriber.onEvent(AgentBackendEvent.sessionEndError("aborted"));
            return;
        }

        if (sessionsThatFail.contains(sessionId)) {
            subscriber.onEvent(AgentBackendEvent.sessionEndError("simulated backend failure"));
            return;
        }

        List<AgentBackendEvent> seq = eventSequence;
        boolean hasTerminal = false;
        for (AgentBackendEvent event : seq) {
            if (abortedSessions.contains(sessionId)) {
                subscriber.onEvent(AgentBackendEvent.sessionEndError("aborted mid-stream"));
                return;
            }
            subscriber.onEvent(event);
            if (event.getType() == AgentBackendEvent.Type.SESSION_END_SUCCESS
                    || event.getType() == AgentBackendEvent.Type.SESSION_END_ERROR) {
                hasTerminal = true;
                break;
            }
        }
        if (!hasTerminal) {
            // Re-check abort: abort() may have been called after the last event was emitted
            // but before we reach this implicit SESSION_END_SUCCESS.
            if (abortedSessions.contains(sessionId)) {
                subscriber.onEvent(AgentBackendEvent.sessionEndError("aborted"));
            } else {
                subscriber.onEvent(AgentBackendEvent.sessionEndSuccess());
            }
        }
    }

    @Override
    public void abort(String sessionId) {
        log.info("MockAgentBackend.abort sessionId={}", sessionId);
        abortedSessions.add(sessionId);
    }

    @Override
    public void persistExecution(String sessionId, String worktreePath) {
        log.info(
                "MockAgentBackend.persistExecution sessionId={} worktreePath={}",
                sessionId,
                worktreePath);
        // ConcurrentHashMap does not allow null values; use an explicit sentinel instead.
        persistedExecutions.put(sessionId, worktreePath != null ? worktreePath : "");
    }

    @Override
    public AgentCapabilities capabilities() {
        return capabilities;
    }

    // ── test-inspection helpers ───────────────────────────────────────────────

    /** Returns true if {@link #abort} was called for the given session id. */
    public boolean wasAborted(String sessionId) {
        return abortedSessions.contains(sessionId);
    }

    /**
     * Returns the worktree path that was last persisted for the given session id, or {@code null}
     * if {@link #persistExecution} was never called for it. Returns {@code null} when {@code null}
     * was passed as the worktree path.
     */
    public String getPersistedWorktreePath(String sessionId) {
        String value = persistedExecutions.get(sessionId);
        if (value == null) return null; // never called
        return value.isEmpty() ? null : value; // null was passed as worktreePath
    }
}
