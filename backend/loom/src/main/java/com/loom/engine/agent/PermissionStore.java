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

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Holds pending {@link CompletableFuture}&lt;{@link PermissionDecision}&gt; instances keyed by
 * permission request id. The agent thread registers a future before emitting {@link
 * AgentBackendEvent.Type#PERMISSION_REQUEST}; the HTTP handler (allow/deny routes) completes it,
 * unblocking the agent thread.
 */
public class PermissionStore {

    private final ConcurrentHashMap<String, CompletableFuture<PermissionDecision>> pending =
            new ConcurrentHashMap<>();

    /**
     * Registers a new pending permission request. Returns the future that the agent thread should
     * block on.
     *
     * @param requestId unique id for this permission request
     * @return the future to block on
     */
    public CompletableFuture<PermissionDecision> register(String requestId) {
        CompletableFuture<PermissionDecision> future = new CompletableFuture<>();
        pending.put(requestId, future);
        return future;
    }

    /**
     * Resolves a pending permission request with the given decision.
     *
     * @param requestId the permission request id
     * @param decision the decision to complete the future with
     * @return {@code true} if the request was found and resolved, {@code false} if unknown
     */
    public boolean resolve(String requestId, PermissionDecision decision) {
        CompletableFuture<PermissionDecision> future = pending.remove(requestId);
        if (future == null) return false;
        future.complete(decision);
        return true;
    }

    /**
     * Withdraws a pending request without a decision: the waiting agent thread is released with a
     * cancellation and a later {@link #resolve} for the same id finds nothing.
     *
     * @return {@code true} if the request was pending
     */
    public boolean revoke(String requestId) {
        CompletableFuture<PermissionDecision> future = pending.remove(requestId);
        if (future == null) return false;
        future.cancel(false);
        return true;
    }

    /**
     * Returns the pending future for the given request id, without removing it.
     *
     * @param requestId the permission request id
     * @return the future if present
     */
    public Optional<CompletableFuture<PermissionDecision>> get(String requestId) {
        return Optional.ofNullable(pending.get(requestId));
    }

    /** Returns {@code true} if there is a pending request with the given id. */
    public boolean hasPending(String requestId) {
        return pending.containsKey(requestId);
    }
}
