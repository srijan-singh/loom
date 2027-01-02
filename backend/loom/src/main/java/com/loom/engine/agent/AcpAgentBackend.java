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
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import com.agentclientprotocol.sdk.client.AcpClient;
import com.agentclientprotocol.sdk.client.AcpSyncClient;
import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import com.agentclientprotocol.sdk.client.transport.StdioAcpClientTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.spec.AcpSchema.AgentMessageChunk;
import com.agentclientprotocol.sdk.spec.AcpSchema.AvailableCommandsUpdate;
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
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallContent;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallContentBlock;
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
 * <p>Limitations: the session opens with no MCP servers (the agent uses its own), and {@code
 * persistExecution} only records the worktree in memory (the caller owns database persistence of
 * {@code AgentExecution.backendSessionId}).
 */
@Slf4j
// AcpAgentBackend is the sole ACP SDK boundary: it coordinates SDK transport, permissions,
// and capability probing in one adapter.
@SuppressWarnings({"checkstyle:ClassDataAbstractionCoupling", "checkstyle:ClassFanOutComplexity"})
public class AcpAgentBackend implements AgentBackend, AutoCloseable {

    /**
     * Backstop for one prompt of a hung agent. The time a node may actively work is bounded by its
     * node timeout, which excludes the wait for permission answers; this must outlast those waits.
     */
    public static final Duration DEFAULT_PROMPT_TIMEOUT = Duration.ofMinutes(30);

    /** Default time to wait for a user to answer a permission request. */
    public static final Duration DEFAULT_PERMISSION_TIMEOUT = Duration.ofMinutes(10);

    private final AgentParameters launch;
    private final PermissionStore permissionStore;
    private final Duration promptTimeout;
    private final Duration permissionTimeout;
    private final AgentCapabilityProbe capabilityProbe;

    private final ConcurrentHashMap<String, AgentEventSubscriber> subscribers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> worktrees = new ConcurrentHashMap<>();

    /** Permission request ids awaiting an answer, by ACP session; revoked when it is abandoned. */
    private final ConcurrentHashMap<String, Set<String>> openPermissionRequests =
            new ConcurrentHashMap<>();

    /** Sessions aborted while a prompt was running: they may no longer be granted anything. */
    private final Set<String> abortedSessions = ConcurrentHashMap.newKeySet();

    /** Requests each ACP session may approve on its own; absent means every request waits. */
    private final ConcurrentHashMap<String, ApprovalLevel> autoApprovals =
            new ConcurrentHashMap<>();

    /**
     * The directory each auto-approving ACP session works in: what a write may not leave (D-019).
     */
    private final ConcurrentHashMap<String, Path> sessionRoots = new ConcurrentHashMap<>();

    /** Tool names by session, then tool call id: ACP updates after the first may omit the name. */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> toolNames =
            new ConcurrentHashMap<>();

    private volatile AcpSyncClient client;
    private AcpSchema.Implementation agentInfo;
    private boolean closed;
    private volatile Consumer<String> terminationListener = reason -> {};

    public AcpAgentBackend(
            AgentParameters launch,
            PermissionStore permissionStore,
            Duration promptTimeout,
            Duration permissionTimeout) {
        this(launch, permissionStore, promptTimeout, permissionTimeout, "unknown");
    }

    public AcpAgentBackend(
            AgentParameters launch,
            PermissionStore permissionStore,
            Duration promptTimeout,
            Duration permissionTimeout,
            String agentType) {
        this.launch = launch;
        this.permissionStore = permissionStore;
        this.promptTimeout = promptTimeout;
        this.permissionTimeout = permissionTimeout;
        this.capabilityProbe = new AgentCapabilityProbe(agentType, launch.getCommand());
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
                DEFAULT_PERMISSION_TIMEOUT,
                agentType);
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

    /**
     * Registers a listener told when the agent process ends without {@link #close()} having been
     * called. It is invoked once per unexpected exit, from a transport thread.
     */
    public void onTerminated(Consumer<String> listener) {
        this.terminationListener = listener;
    }

    /**
     * Starts the agent and returns its reported identity; idempotent.
     *
     * @throws AgentBackendException if the agent cannot be started, or this backend was closed
     */
    public synchronized AcpSchema.Implementation connect() throws AgentBackendException {
        connectedClient();
        return agentInfo;
    }

    private synchronized AcpSyncClient connectedClient() throws AgentBackendException {
        if (closed) {
            throw new AgentBackendException("ACP agent connection is closed");
        }
        if (client != null) {
            return client;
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
            AcpSyncClient started = created;
            transport
                    .awaitTermination()
                    .subscribe(
                            ignored -> {},
                            error -> handleTermination(started, error.getMessage()),
                            () -> handleTermination(started, null));
            return created;
        } catch (RuntimeException e) {
            if (created != null) {
                created.close();
            }
            throw new AgentBackendException(
                    "Could not start ACP agent '" + launch.getCommand() + "': " + e.getMessage(),
                    e);
        }
    }

    private void handleTermination(AcpSyncClient ended, String detail) {
        synchronized (this) {
            if (client != ended) {
                return; // closed on purpose, or already replaced
            }
            client = null; // cleared before closing so this is not mistaken for a close() again
        }
        // Release the dead client's resources, off the transport callback and the monitor.
        Thread cleanup =
                new Thread(
                        () -> {
                            try {
                                ended.close();
                            } catch (RuntimeException e) {
                                log.debug(
                                        "Closing the exited ACP client failed: {}", e.getMessage());
                            }
                        },
                        "acp-client-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
        log.warn("ACP agent '{}' exited unexpectedly: {}", launch.getCommand(), detail);
        terminationListener.accept(
                detail == null
                        ? "The agent process exited"
                        : "The agent process exited: " + detail);
    }

    @Override
    public String createSession(AgentSessionRequest request) throws AgentBackendException {
        AcpSyncClient active = connectedClient();
        String cwd =
                request.getWorktreePath() != null
                        ? request.getWorktreePath()
                        : System.getProperty("user.dir");
        try {
            AcpSchema.NewSessionResponse created =
                    active.newSession(new NewSessionRequest(cwd, List.of()));
            if (request.getModel() != null && !request.getModel().isBlank()) {
                selectModel(active, created, request.getModel().trim());
            }
            if (request.getAutoApprove() != null) {
                autoApprovals.put(created.sessionId(), request.getAutoApprove());
                sessionRoots.put(created.sessionId(), Path.of(cwd));
            }
            return created.sessionId();
        } catch (RuntimeException e) {
            throw new AgentBackendException("session/new failed: " + e.getMessage(), e);
        }
    }

    /** Selects {@code model} through the agent's own "model" config option, or fails loudly. */
    private static void selectModel(
            AcpSyncClient active, AcpSchema.NewSessionResponse created, String model)
            throws AgentBackendException {
        List<AcpSchema.SessionConfigOption> options =
                created.configOptions() == null ? List.of() : created.configOptions();
        for (AcpSchema.SessionConfigOption option : options) {
            if (option instanceof AcpSchema.SessionConfigSelect select
                    && AcpSchema.SessionConfigOptionCategory.MODEL.equals(select.category())) {
                try {
                    active.setSessionConfigOption(
                            AcpSchema.SetSessionConfigOptionRequest.select(
                                    created.sessionId(), select.id(), model));
                    return;
                } catch (RuntimeException e) {
                    throw new AgentBackendException(
                            "The agent did not accept model '" + model + "': " + e.getMessage(), e);
                }
            }
        }
        throw new AgentBackendException("The agent does not let Loom choose a model");
    }

    @Override
    public void sendPrompt(String sessionId, String prompt, AgentEventSubscriber subscriber) {
        AcpSyncClient active = client;
        if (active == null) {
            subscriber.onEvent(AgentBackendEvent.sessionEndError("The agent is not connected"));
            return;
        }
        subscribers.put(sessionId, subscriber);
        try {
            AcpSchema.PromptResponse response =
                    active.prompt(PromptRequest.text(sessionId, prompt));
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
            toolNames.remove(sessionId);
            revokePermissionRequests(sessionId);
            abortedSessions.remove(sessionId);
        }
    }

    @Override
    public void endSession(String sessionId) {
        autoApprovals.remove(sessionId);
        sessionRoots.remove(sessionId);
    }

    @Override
    public void abort(String sessionId) {
        // Approvals already shown for this session must stop being answerable before the agent is
        // told to stop: a late Allow would otherwise still be handed back to it.
        if (subscribers.containsKey(sessionId)) {
            abortedSessions.add(sessionId);
        }
        revokePermissionRequests(sessionId);
        try {
            AcpSyncClient active = client;
            if (active != null) {
                active.cancel(new CancelNotification(sessionId));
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
    public AgentCapabilities capabilities() {
        return capabilityProbe.discover();
    }

    /** Stops the agent. Terminal: a closed backend never starts a new agent process. */
    @Override
    public synchronized void close() {
        closed = true;
        capabilityProbe.close();
        AcpSyncClient active = client;
        client = null; // cleared first so the transport's exit is not reported as unexpected
        if (active != null) {
            active.close();
        }
    }

    // ── ACP → AgentBackendEvent ──────────────────────────────────────────────

    private void onSessionUpdate(SessionNotification notification) {
        Object update = notification.update();
        if (update instanceof AvailableCommandsUpdate commandsUpdate) {
            List<AgentCapabilities.Command> parsed =
                    commandsUpdate.availableCommands() == null
                            ? List.of()
                            : commandsUpdate.availableCommands().stream()
                                    .map(
                                            c ->
                                                    new AgentCapabilities.Command(
                                                            c.name(), c.description()))
                                    .toList();
            capabilityProbe.recordCommands(parsed);
            return;
        }
        String sessionId = notification.sessionId();
        AgentEventSubscriber subscriber = subscribers.get(sessionId);
        if (subscriber == null) {
            return;
        }
        if (update instanceof AgentMessageChunk chunk) {
            if (chunk.content() instanceof TextContent text) {
                subscriber.onEvent(AgentBackendEvent.token(text.text()));
            }
        } else if (update instanceof ToolCall call) {
            String name = toolName(call.name(), call.title());
            toolNames
                    .computeIfAbsent(sessionId, id -> new ConcurrentHashMap<>())
                    .put(String.valueOf(call.toolCallId()), name);
            log.info("Agent action in ACP session {}: {} ({})", sessionId, name, call.kind());
            subscriber.onEvent(AgentBackendEvent.toolCall(name, toMap(call.rawInput())));
        } else if (update instanceof ToolCallUpdateNotification result
                && (ToolCallStatus.COMPLETED.equals(result.status())
                        || ToolCallStatus.FAILED.equals(result.status()))) {
            Map<String, String> known = toolNames.get(sessionId);
            String remembered =
                    known == null ? null : known.remove(String.valueOf(result.toolCallId()));
            String name =
                    result.name() != null && !result.name().isBlank()
                            ? result.name()
                            : remembered != null ? remembered : toolName(null, result.title());
            subscriber.onEvent(AgentBackendEvent.toolResult(name, resultText(result)));
        }
    }

    /** The tool's raw output when it has one, otherwise the text of its content blocks. */
    private static String resultText(ToolCallUpdateNotification result) {
        if (result.rawOutput() != null) {
            return String.valueOf(result.rawOutput());
        }
        StringBuilder text = new StringBuilder();
        List<ToolCallContent> content = result.content();
        if (content != null) {
            for (ToolCallContent item : content) {
                if (item instanceof ToolCallContentBlock block
                        && block.content() instanceof TextContent part
                        && part.text() != null) {
                    text.append(part.text());
                }
            }
        }
        return text.toString();
    }

    private void revokePermissionRequests(String sessionId) {
        Set<String> open = openPermissionRequests.remove(sessionId);
        if (open != null) {
            open.forEach(permissionStore::revoke);
        }
    }

    private RequestPermissionResponse onPermissionRequest(RequestPermissionRequest request) {
        AgentEventSubscriber subscriber = subscribers.get(request.sessionId());
        if (subscriber == null || abortedSessions.contains(request.sessionId())) {
            return new RequestPermissionResponse(new PermissionCancelled());
        }
        ApprovalLevel auto = autoApprovals.getOrDefault(request.sessionId(), ApprovalLevel.ASK);
        ApprovalLevel needed = approvalNeeded(requestKind(request));
        // A lasting grant would outlive this session's policy, so only "once" is approved here.
        if (auto.covers(needed)
                && (needed != ApprovalLevel.WRITE || writesStayInside(request))
                && request.options() != null
                && request.options().stream()
                        .anyMatch(o -> PermissionOptionKind.ALLOW_ONCE.equals(o.kind()))) {
            String title = request.toolCall().title();
            log.info(
                    "Auto-approved a {} request in ACP session {}: {}",
                    needed,
                    request.sessionId(),
                    title);
            subscriber.onEvent(
                    AgentBackendEvent.permissionAutoApproved(
                            UUID.randomUUID().toString(),
                            (title == null ? "Agent action" : title)
                                    + " ["
                                    + needed.name().toLowerCase(Locale.ROOT)
                                    + "]"));
            if (abortedSessions.contains(request.sessionId())) {
                return new RequestPermissionResponse(new PermissionCancelled());
            }
            return responseFor(PermissionDecision.ALLOW, request.options());
        }
        log.info(
                "Asking the user: {} request in ACP session {} (auto-approve {})",
                needed,
                request.sessionId(),
                auto);
        String requestId = UUID.randomUUID().toString();
        var decisionFuture = permissionStore.register(requestId);
        openPermissionRequests
                .computeIfAbsent(request.sessionId(), id -> ConcurrentHashMap.newKeySet())
                .add(requestId);
        try {
            if (abortedSessions.contains(request.sessionId())) {
                // Aborted between the check above and registering: never announce this one.
                return new RequestPermissionResponse(new PermissionCancelled());
            }
            String title = request.toolCall() == null ? null : request.toolCall().title();
            subscriber.onEvent(
                    AgentBackendEvent.permissionRequest(
                            requestId,
                            describe(
                                    title == null ? "Agent requests permission" : title, request)));
            PermissionDecision decision =
                    decisionFuture.get(permissionTimeout.toMillis(), TimeUnit.MILLISECONDS);
            subscriber.onEvent(
                    AgentBackendEvent.permissionResolved(
                            requestId, decision.name().toLowerCase(Locale.ROOT)));
            return responseFor(decision, request.options());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            announceUnanswered(subscriber, requestId, "cancelled");
            return new RequestPermissionResponse(new PermissionCancelled());
        } catch (TimeoutException e) {
            announceUnanswered(subscriber, requestId, "expired");
            return new RequestPermissionResponse(new PermissionCancelled());
        } catch (java.util.concurrent.ExecutionException | CancellationException e) {
            announceUnanswered(subscriber, requestId, "cancelled");
            return new RequestPermissionResponse(new PermissionCancelled());
        } finally {
            // No-op once resolved; otherwise drops the request nobody will answer any more.
            permissionStore.resolve(requestId, PermissionDecision.DENY);
            Set<String> open = openPermissionRequests.get(request.sessionId());
            if (open != null) {
                open.remove(requestId);
            }
        }
    }

    /** The kind of tool a request is for. */
    private AcpSchema.ToolKind requestKind(RequestPermissionRequest request) {
        if (request.toolCall() == null) {
            return null;
        }
        return request.toolCall().kind();
    }

    /**
     * Whether every location a write request names lies inside the session's worktree. A request
     * that names none, or one that cannot be resolved, is not known to stay inside: it asks.
     */
    private boolean writesStayInside(RequestPermissionRequest request) {
        Path root = sessionRoots.get(request.sessionId());
        List<AcpSchema.ToolCallLocation> locations =
                request.toolCall() == null ? null : request.toolCall().locations();
        if (root == null || locations == null || locations.isEmpty()) {
            return false;
        }
        try {
            Path realRoot = root.toRealPath();
            for (AcpSchema.ToolCallLocation location : locations) {
                if (location.path() == null
                        || !resolveReal(realRoot.resolve(location.path())).startsWith(realRoot)) {
                    return false;
                }
            }
            return true;
        } catch (IOException | InvalidPathException e) {
            return false;
        }
    }

    /**
     * {@code path} as the OS resolves it: components are walked in order, symlinks (dangling ones
     * too) are followed where met, and {@code ..} applies to the already resolved parent.
     */
    private static Path resolveReal(Path path) throws IOException {
        return resolveReal(path, 0);
    }

    private static Path resolveReal(Path path, int depth) throws IOException {
        if (depth > 40) {
            throw new IOException("Too many symbolic links: " + path);
        }
        Path current = path.getRoot();
        for (Path name : path) {
            String part = name.toString();
            if (".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                Path parent = current.getParent();
                current = parent == null ? current : parent;
                continue;
            }
            Path next = current.resolve(part);
            if (Files.isSymbolicLink(next)) {
                next = resolveReal(current.resolve(Files.readSymbolicLink(next)), depth + 1);
            }
            current = next;
        }
        return current;
    }

    /** The level a tool kind needs; {@code null} (never auto-approved) for kinds not known safe. */
    private static ApprovalLevel approvalNeeded(AcpSchema.ToolKind kind) {
        if (kind == null) {
            return null;
        }
        return switch (kind) {
            case READ, SEARCH, THINK -> ApprovalLevel.READ;
            case EDIT, MOVE, DELETE -> ApprovalLevel.WRITE;
            case EXECUTE, FETCH -> ApprovalLevel.COMMANDS;
            default -> null;
        };
    }

    /**
     * Allow means "just this once". When the agent offers only a lasting grant, the prompt says so,
     * since pressing Allow will then select it.
     */
    private static String describe(String title, RequestPermissionRequest request) {
        List<PermissionOption> options = request.options();
        boolean once = false;
        boolean always = false;
        if (options != null) {
            for (PermissionOption option : options) {
                once |= PermissionOptionKind.ALLOW_ONCE.equals(option.kind());
                always |= PermissionOptionKind.ALLOW_ALWAYS.equals(option.kind());
            }
        }
        return always && !once
                ? title
                        + "\n\nThe agent only offers a lasting grant: Allow will keep this"
                        + " permission for later requests too, until revoked in the agent."
                : title;
    }

    /** Tells the subscriber an announced permission request ended without a user decision. */
    private void announceUnanswered(
            AgentEventSubscriber subscriber, String requestId, String reason) {
        // Withdrawn first, so an answer arriving now is refused rather than acknowledged.
        permissionStore.revoke(requestId);
        try {
            subscriber.onEvent(AgentBackendEvent.permissionResolved(requestId, reason));
        } catch (RuntimeException e) {
            log.warn(
                    "Could not report permission request {} as {}: {}",
                    requestId,
                    reason,
                    e.getMessage());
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
