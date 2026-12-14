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

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.agentclientprotocol.sdk.client.AcpClient;
import com.agentclientprotocol.sdk.client.AcpSyncClient;
import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import com.agentclientprotocol.sdk.client.transport.StdioAcpClientTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.spec.AcpSchema.AgentMessageChunk;
import com.agentclientprotocol.sdk.spec.AcpSchema.CancelNotification;
import com.agentclientprotocol.sdk.spec.AcpSchema.NewSessionRequest;
import com.agentclientprotocol.sdk.spec.AcpSchema.PermissionCancelled;
import com.agentclientprotocol.sdk.spec.AcpSchema.PermissionOption;
import com.agentclientprotocol.sdk.spec.AcpSchema.PermissionOptionKind;
import com.agentclientprotocol.sdk.spec.AcpSchema.PermissionSelected;
import com.agentclientprotocol.sdk.spec.AcpSchema.PromptRequest;
import com.agentclientprotocol.sdk.spec.AcpSchema.RequestPermissionRequest;
import com.agentclientprotocol.sdk.spec.AcpSchema.RequestPermissionResponse;
import com.agentclientprotocol.sdk.spec.AcpSchema.SessionNotification;
import com.agentclientprotocol.sdk.spec.AcpSchema.TextContent;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCall;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallStatus;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallUpdateNotification;

/**
 * {@link AgentBackend} that drives any coding agent speaking the Agent Client Protocol (ACP) over
 * stdio: OpenCode and Gemini CLI natively, Claude Code and Codex through their ACP adapters.
 *
 * <p>One agent subprocess is started lazily on first use and serves every session of this backend.
 * ACP updates are mapped onto {@link AgentBackendEvent}s; agent permission requests are surfaced as
 * {@link AgentBackendEvent.Type#PERMISSION_REQUEST} and block until the {@link PermissionStore}
 * future is resolved.
 *
 * <p>Limitations: {@code allowedMcpIds} is not yet mapped to ACP MCP server configs, and {@code
 * persistExecution} only records the worktree in memory (the caller owns database persistence of
 * {@code AgentExecution.backendSessionId}).
 */
@Slf4j
public class AcpAgentBackend implements AgentBackend, AutoCloseable {

    /** Default time the agent may take to answer one prompt (a local model may load first). */
    public static final Duration DEFAULT_PROMPT_TIMEOUT = Duration.ofMinutes(3);

    /** Default time to wait for a user to answer a permission request. */
    public static final Duration DEFAULT_PERMISSION_TIMEOUT = Duration.ofMinutes(10);

    private final AgentParameters launch;
    private final PermissionStore permissionStore;
    private final Duration promptTimeout;
    private final Duration permissionTimeout;

    private final ConcurrentHashMap<String, AgentEventSubscriber> subscribers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> pendingSkill = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> worktrees = new ConcurrentHashMap<>();

    private AcpSyncClient client;
    private AcpSchema.Implementation agentInfo;

    public AcpAgentBackend(
            AgentParameters launch,
            PermissionStore permissionStore,
            Duration promptTimeout,
            Duration permissionTimeout) {
        this.launch = launch;
        this.permissionStore = permissionStore;
        this.promptTimeout = promptTimeout;
        this.permissionTimeout = permissionTimeout;
    }

    /**
     * Builds a backend for a known agent type.
     *
     * @param agentType {@code opencode}, {@code claude}, {@code codex} or {@code other}
     * @param agentPath executable of the agent (required for {@code opencode} and {@code other})
     * @throws IllegalArgumentException if the type cannot be launched with the given path
     */
    public static AcpAgentBackend forAgent(String agentType, String agentPath) {
        return new AcpAgentBackend(
                launchParameters(agentType, agentPath),
                new PermissionStore(),
                DEFAULT_PROMPT_TIMEOUT,
                DEFAULT_PERMISSION_TIMEOUT);
    }

    static AgentParameters launchParameters(String agentType, String agentPath) {
        boolean hasPath = agentPath != null && !agentPath.isBlank();
        String type = agentType == null ? "" : agentType;
        switch (type) {
            case "opencode":
                return AgentParameters.builder(hasPath ? agentPath : "opencode").arg("acp").build();
            case "claude":
                // Claude Code speaks ACP through Zed's adapter, which launches `claude` itself.
                return AgentParameters.builder("npx")
                        .args("-y", "@agentclientprotocol/claude-agent-acp")
                        .build();
            case "codex":
                return AgentParameters.builder("npx")
                        .args("-y", "@zed-industries/codex-acp")
                        .build();
            default:
                if (!hasPath) {
                    throw new IllegalArgumentException(
                            "agentPath is required for agent type '" + type + "'");
                }
                // An unknown agent is assumed to speak ACP on stdio with no arguments.
                return AgentParameters.builder(agentPath).build();
        }
    }

    /** Store the route layer resolves when the agent asks for permission. */
    public PermissionStore getPermissionStore() {
        return permissionStore;
    }

    /** Starts the agent and returns its reported identity; idempotent. */
    public synchronized AcpSchema.Implementation connect() throws AgentBackendException {
        if (client != null) {
            return agentInfo;
        }
        AcpSyncClient created = null;
        try {
            StdioAcpClientTransport transport = new StdioAcpClientTransport(launch);
            created =
                    AcpClient.sync(transport)
                            .requestTimeout(Duration.ofSeconds(60))
                            .promptTimeout(promptTimeout)
                            .sessionUpdateHandler(this::onSessionUpdate)
                            .requestPermissionHandler(this::onPermissionRequest)
                            .build();
            AcpSchema.InitializeResponse init = created.initialize();
            agentInfo = init.agentInfo();
            client = created;
            return agentInfo;
        } catch (RuntimeException e) {
            if (created != null) {
                created.close();
            }
            throw new AgentBackendException(
                    "Could not start ACP agent '" + launch.getCommand() + "': " + e.getMessage(),
                    e);
        }
    }

    @Override
    public String createSession(AgentSessionRequest request) throws AgentBackendException {
        connect();
        String cwd =
                request.getWorktreePath() != null
                        ? request.getWorktreePath()
                        : System.getProperty("user.dir");
        try {
            String sessionId = client.newSession(new NewSessionRequest(cwd, List.of())).sessionId();
            if (request.getSkillContent() != null && !request.getSkillContent().isBlank()) {
                // ACP has no system-prompt field; the skill is prepended to the first prompt.
                pendingSkill.put(sessionId, request.getSkillContent());
            }
            return sessionId;
        } catch (RuntimeException e) {
            throw new AgentBackendException("session/new failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void sendPrompt(String sessionId, String prompt, AgentEventSubscriber subscriber) {
        subscribers.put(sessionId, subscriber);
        try {
            String skill = pendingSkill.remove(sessionId);
            String text = skill == null ? prompt : skill + "\n\n" + prompt;
            AcpSchema.PromptResponse response = client.prompt(PromptRequest.text(sessionId, text));
            if (AcpSchema.StopReason.END_TURN.equals(response.stopReason())) {
                subscriber.onEvent(AgentBackendEvent.sessionEndSuccess());
            } else {
                subscriber.onEvent(
                        AgentBackendEvent.sessionEndError(
                                "Agent stopped: " + response.stopReason().value()));
            }
        } catch (RuntimeException e) {
            log.warn("ACP prompt failed for session {}: {}", sessionId, e.getMessage());
            subscriber.onEvent(AgentBackendEvent.sessionEndError(String.valueOf(e.getMessage())));
        } finally {
            subscribers.remove(sessionId);
        }
    }

    @Override
    public void abort(String sessionId) {
        try {
            if (client != null) {
                client.cancel(new CancelNotification(sessionId));
            }
        } catch (RuntimeException e) {
            log.warn("ACP cancel failed for session {}: {}", sessionId, e.getMessage());
        }
    }

    @Override
    public void persistExecution(String sessionId, String worktreePath) {
        worktrees.put(sessionId, worktreePath == null ? "" : worktreePath);
    }

    @Override
    public synchronized void close() {
        if (client != null) {
            client.close();
            client = null;
        }
    }

    // ── ACP → AgentBackendEvent ──────────────────────────────────────────────

    private void onSessionUpdate(SessionNotification notification) {
        AgentEventSubscriber subscriber = subscribers.get(notification.sessionId());
        if (subscriber == null) {
            return;
        }
        Object update = notification.update();
        if (update instanceof AgentMessageChunk chunk) {
            if (chunk.content() instanceof TextContent text) {
                subscriber.onEvent(AgentBackendEvent.token(text.text()));
            }
        } else if (update instanceof ToolCall call) {
            subscriber.onEvent(
                    AgentBackendEvent.toolCall(
                            toolName(call.name(), call.title()), toMap(call.rawInput())));
        } else if (update instanceof ToolCallUpdateNotification result
                && (ToolCallStatus.COMPLETED.equals(result.status())
                        || ToolCallStatus.FAILED.equals(result.status()))) {
            subscriber.onEvent(
                    AgentBackendEvent.toolResult(
                            toolName(result.name(), result.title()),
                            String.valueOf(result.rawOutput())));
        }
    }

    private RequestPermissionResponse onPermissionRequest(RequestPermissionRequest request) {
        AgentEventSubscriber subscriber = subscribers.get(request.sessionId());
        if (subscriber == null) {
            return new RequestPermissionResponse(new PermissionCancelled());
        }
        String requestId = UUID.randomUUID().toString();
        var decisionFuture = permissionStore.register(requestId);
        String title = request.toolCall() == null ? null : request.toolCall().title();
        subscriber.onEvent(
                AgentBackendEvent.permissionRequest(
                        requestId, title == null ? "Agent requests permission" : title));
        try {
            PermissionDecision decision =
                    decisionFuture.get(permissionTimeout.toMillis(), TimeUnit.MILLISECONDS);
            subscriber.onEvent(
                    AgentBackendEvent.permissionResolved(requestId, decision.name().toLowerCase()));
            return responseFor(decision, request.options());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new RequestPermissionResponse(new PermissionCancelled());
        } catch (TimeoutException | java.util.concurrent.ExecutionException e) {
            permissionStore.resolve(requestId, PermissionDecision.DENY);
            return new RequestPermissionResponse(new PermissionCancelled());
        }
    }

    private static RequestPermissionResponse responseFor(
            PermissionDecision decision, List<PermissionOption> options) {
        List<PermissionOptionKind> preferred =
                decision == PermissionDecision.ALLOW
                        ? List.of(
                                PermissionOptionKind.ALLOW_ONCE, PermissionOptionKind.ALLOW_ALWAYS)
                        : List.of(
                                PermissionOptionKind.REJECT_ONCE,
                                PermissionOptionKind.REJECT_ALWAYS);
        for (PermissionOptionKind kind : preferred) {
            for (PermissionOption option : options) {
                if (kind.equals(option.kind())) {
                    return new RequestPermissionResponse(new PermissionSelected(option.optionId()));
                }
            }
        }
        return new RequestPermissionResponse(new PermissionCancelled());
    }

    private static String toolName(String name, String title) {
        if (name != null && !name.isBlank()) {
            return name;
        }
        return title == null ? "tool" : title;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toMap(Object rawInput) {
        if (rawInput instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return rawInput == null ? Map.of() : Map.of("input", rawInput);
    }
}
