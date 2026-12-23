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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * The engine's connection to its coding agent: one long-lived {@link AcpAgentBackend}, started at
 * engine initialization from {@code --agent-type} / {@code --agent-path}.
 *
 * <p>Connecting runs in the background so the engine can announce its port immediately; progress is
 * exposed through {@link #status()} (served on {@code GET /health}). Initialization is the ACP
 * handshake. When {@code verifyPrompt} is set, a one-shot prompt must also be answered with text,
 * which proves the agent is signed in and its model responds — used once during onboarding.
 */
@Slf4j
public class AgentConnection implements AutoCloseable {

    /** Lifecycle of the agent connection. */
    public enum State {
        CONNECTING,
        CONNECTED,
        FAILED
    }

    private static final String VERIFY_PROMPT = "Reply with the single word: ok";

    private final AcpAgentBackend backend;
    private volatile State state;
    private volatile String version;
    private volatile String error;

    /** Set under the lock once the connection was closed or the agent process died. */
    private boolean ended;

    /**
     * @param backend the long-lived backend, or {@code null} if it could not be built
     */
    private AgentConnection(AcpAgentBackend backend, String initialError) {
        this.backend = backend;
        this.state = initialError == null ? State.CONNECTING : State.FAILED;
        this.error = initialError;
        if (backend != null) {
            backend.onTerminated(this::agentExited);
        }
    }

    /**
     * Builds a connection for the given agent. Never throws: an agent that cannot be launched
     * yields a connection already in {@link State#FAILED}.
     */
    public static AgentConnection create(String agentType, String agentPath) {
        try {
            return new AgentConnection(AcpAgentBackend.forAgent(agentType, agentPath), null);
        } catch (IllegalArgumentException e) {
            return new AgentConnection(null, e.getMessage());
        }
    }

    /** Wraps an already-built backend. Visible for tests. */
    static AgentConnection of(AcpAgentBackend backend) {
        return new AgentConnection(backend, null);
    }

    /** The long-lived backend, or {@code null} when the connection failed before it was built. */
    public AgentBackend backend() {
        return backend;
    }

    /**
     * The store the agent blocks on for permission requests, or {@code null} when the connection
     * failed before the backend was built. Route handlers resolve decisions through it.
     */
    public PermissionStore permissionStore() {
        return backend == null ? null : backend.getPermissionStore();
    }

    /** Starts connecting in a background thread; no-op if the connection already failed. */
    public void start(boolean verifyPrompt) {
        if (backend == null) {
            return;
        }
        Thread thread = new Thread(() -> connect(verifyPrompt), "agent-connection");
        thread.setDaemon(true);
        thread.start();
    }

    /** Runs the connection steps on the calling thread. Visible for tests. */
    void connect(boolean verifyPrompt) {
        Path scratch = null;
        boolean connected = false;
        try {
            AcpSchema.Implementation info = backend.connect();
            String described = describe(info);
            if (verifyPrompt) {
                scratch = Files.createTempDirectory("loom-agent-verify-");
                String failure = verify(scratch);
                if (failure != null) {
                    fail(failure);
                    return;
                }
            }
            connected = publishConnected(described);
        } catch (AgentBackendException | IOException e) {
            fail(e.getMessage());
        } finally {
            if (!connected) {
                backend.close(); // do not leave an agent process behind a failed connection
            }
            deleteQuietly(scratch);
        }
    }

    /** Publishes CONNECTED unless the connection was closed or the agent died meanwhile. */
    private synchronized boolean publishConnected(String described) {
        if (ended) {
            return false;
        }
        version = described;
        state = State.CONNECTED;
        log.info("Connected to agent {}", described);
        return true;
    }

    /** The agent process ended without us closing it: stop reporting the stale connection. */
    private synchronized void agentExited(String reason) {
        ended = true;
        fail(reason);
    }

    /** Sends the verification prompt; returns a failure message, or {@code null} on success. */
    private String verify(Path scratch) throws AgentBackendException {
        String sessionId =
                backend.createSession(
                        AgentSessionRequest.builder()
                                .agentId("agent-verify")
                                .worktreePath(scratch.toString())
                                .build());
        AtomicBoolean answered = new AtomicBoolean();
        AtomicReference<String> failure = new AtomicReference<>();
        backend.sendPrompt(
                sessionId,
                VERIFY_PROMPT,
                event -> {
                    switch (event.getType()) {
                        case TOKEN -> {
                            if (event.getToken() != null && !event.getToken().isBlank()) {
                                answered.set(true);
                            }
                        }
                        case PERMISSION_REQUEST ->
                                // Nobody is present to approve tools during verification.
                                backend.getPermissionStore()
                                        .resolve(event.getRequestId(), PermissionDecision.DENY);
                        case SESSION_END_ERROR -> failure.set(event.getErrorMessage());
                        default -> {}
                    }
                });
        if (failure.get() != null) {
            return failure.get();
        }
        return answered.get() ? null : "The agent returned an empty answer";
    }

    private void fail(String message) {
        error = message == null ? "Agent connection failed" : message;
        state = State.FAILED;
        log.warn("Agent connection failed: {}", error);
    }

    /**
     * Why the agent cannot take work yet, or {@code null} when it can. Work is only accepted once
     * the connection — including the model check, when one was requested — has finished.
     */
    public String notReadyReason() {
        State observed = state;
        return switch (observed) {
            case CONNECTED -> null;
            case CONNECTING -> "the coding agent is still connecting or being verified";
            case FAILED -> "the coding agent is not available: " + error;
        };
    }

    /** Snapshot for {@code GET /health}: {@code state}, plus {@code version} or {@code error}. */
    public Map<String, Object> status() {
        State observed = state; // one read, so the payload matches the reported state
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", observed.name().toLowerCase(Locale.ROOT));
        if (observed == State.CONNECTED) {
            status.put("version", version);
        } else if (observed == State.FAILED) {
            status.put("error", error);
        }
        return status;
    }

    @Override
    public void close() {
        synchronized (this) {
            ended = true;
        }
        if (backend != null) {
            backend.close();
        }
    }

    private static String describe(AcpSchema.Implementation info) {
        if (info == null || info.name() == null) {
            return "unknown";
        }
        return info.version() == null ? info.name() : info.name() + " " + info.version();
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try {
            Files.deleteIfExists(dir);
        } catch (IOException ignored) {
            // The agent may have left files behind; the OS temp cleaner owns them.
        }
    }
}
