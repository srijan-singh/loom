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

import lombok.Value;

import java.util.Map;

/**
 * A single raw event emitted by an {@link AgentBackend} implementation during a {@link
 * AgentBackend#sendPrompt} call.
 *
 * <p>Use the static factory methods to construct events, and {@link #getType()} to dispatch on
 * event kind.
 */
@Value
public class AgentBackendEvent {

    /** All recognised event types emitted by an {@link AgentBackend}. */
    public enum Type {
        /** An incremental token from the model's output stream. */
        TOKEN,
        /** The model is requesting a tool call. */
        TOOL_CALL,
        /** A tool call result returned by the backend (after executing the tool). */
        TOOL_RESULT,
        /** The backend is requesting a user permission decision before proceeding. */
        PERMISSION_REQUEST,
        /** A previously pending permission request has been resolved. */
        PERMISSION_RESOLVED,
        /** The session ended successfully. */
        SESSION_END_SUCCESS,
        /** The session ended with an error. */
        SESSION_END_ERROR,
    }

    private Type type;

    /** Token text; non-null only for {@link Type#TOKEN}. */
    private String token;

    /** Tool name; non-null for {@link Type#TOOL_CALL} and {@link Type#TOOL_RESULT}. */
    private String toolName;

    /** Tool input; non-null for {@link Type#TOOL_CALL}. */
    private Map<String, Object> toolInput;

    /** Tool result text; non-null for {@link Type#TOOL_RESULT}. */
    private String toolResult;

    /**
     * Permission request id; non-null for {@link Type#PERMISSION_REQUEST} and {@link
     * Type#PERMISSION_RESOLVED}.
     */
    private String requestId;

    /**
     * Human-readable description of the permission being requested; non-null for {@link
     * Type#PERMISSION_REQUEST}, and for a {@link Type#PERMISSION_RESOLVED} that was auto-approved.
     */
    private String permissionDescription;

    /**
     * How the permission request ended ({@code "allow"} or {@code "deny"} for a user decision,
     * {@code "expired"} on timeout, {@code "cancelled"} if interrupted, {@code "auto"} if the
     * workflow's auto-approve level allowed it without asking); non-null for {@link
     * Type#PERMISSION_RESOLVED}.
     */
    private String permissionDecision;

    /** Error message; non-null for {@link Type#SESSION_END_ERROR}. */
    private String errorMessage;

    // ── static factory methods ────────────────────────────────────────────────

    public static AgentBackendEvent token(String token) {
        return new AgentBackendEvent(Type.TOKEN, token, null, null, null, null, null, null, null);
    }

    public static AgentBackendEvent toolCall(String toolName, Map<String, Object> toolInput) {
        return new AgentBackendEvent(
                Type.TOOL_CALL, null, toolName, toolInput, null, null, null, null, null);
    }

    public static AgentBackendEvent toolResult(String toolName, String toolResult) {
        return new AgentBackendEvent(
                Type.TOOL_RESULT, null, toolName, null, toolResult, null, null, null, null);
    }

    public static AgentBackendEvent permissionRequest(String requestId, String description) {
        return new AgentBackendEvent(
                Type.PERMISSION_REQUEST,
                null,
                null,
                null,
                null,
                requestId,
                description,
                null,
                null);
    }

    public static AgentBackendEvent permissionResolved(String requestId, String decision) {
        return new AgentBackendEvent(
                Type.PERMISSION_RESOLVED, null, null, null, null, requestId, null, decision, null);
    }

    /**
     * A request allowed by the auto-approve level: it is never pending, so one event records it.
     */
    public static AgentBackendEvent permissionAutoApproved(String requestId, String description) {
        return new AgentBackendEvent(
                Type.PERMISSION_RESOLVED,
                null,
                null,
                null,
                null,
                requestId,
                description,
                "auto",
                null);
    }

    public static AgentBackendEvent sessionEndSuccess() {
        return new AgentBackendEvent(
                Type.SESSION_END_SUCCESS, null, null, null, null, null, null, null, null);
    }

    public static AgentBackendEvent sessionEndError(String errorMessage) {
        return new AgentBackendEvent(
                Type.SESSION_END_ERROR, null, null, null, null, null, null, null, errorMessage);
    }
}
