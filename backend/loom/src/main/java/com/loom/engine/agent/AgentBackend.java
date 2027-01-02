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

/**
 * Port (interface) through which the workflow engine drives agent execution. Implementations
 * delegate to a concrete backend such as ACP or opencode. The {@link NodeRunner} only knows this
 * interface.
 *
 * <p>All methods are thread-safe. {@link #abort} in particular must be safe to call from any
 * thread, including the timeout thread that interrupts a running node.
 */
public interface AgentBackend {

    /**
     * Start a new agent session.
     *
     * @param request parameters for the session (agent id, worktree path)
     * @return an opaque backend session id used in subsequent calls
     * @throws AgentBackendException if the backend refuses to create the session
     */
    String createSession(AgentSessionRequest request) throws AgentBackendException;

    /**
     * Send a prompt to a running session and stream backend events to {@code subscriber}.
     *
     * <p>This method blocks until the backend stream ends (either {@link
     * AgentBackendEvent.Type#SESSION_END_SUCCESS} or {@link
     * AgentBackendEvent.Type#SESSION_END_ERROR}). Token, tool-call, and permission events are
     * delivered synchronously to {@code subscriber} in order.
     *
     * @param sessionId backend session id returned by {@link #createSession}
     * @param prompt the user prompt to send
     * @param subscriber receives raw backend events; must be non-null
     */
    void sendPrompt(String sessionId, String prompt, AgentEventSubscriber subscriber);

    /**
     * The caller will send no more prompts to the session: release what it kept for further turns.
     * {@link #sendPrompt} may be called several times before this.
     *
     * @param sessionId backend session id returned by {@link #createSession}
     */
    default void endSession(String sessionId) {}

    /**
     * Abort a running session. Must be safe to call from any thread and must not throw.
     *
     * @param sessionId backend session id to abort
     */
    void abort(String sessionId);

    /**
     * Persist the backend session id and worktree path for crash recovery.
     *
     * @param sessionId backend session id
     * @param worktreePath absolute path of the git worktree for this execution, or {@code null} for
     *     sequential (chain) nodes
     */
    void persistExecution(String sessionId, String worktreePath);

    /**
     * Live capabilities reported by the connected coding agent (never persisted).
     *
     * @return current capabilities, or {@link AgentCapabilities#unknown(String)} when unavailable
     */
    default AgentCapabilities capabilities() {
        return AgentCapabilities.unknown("unknown");
    }
}
