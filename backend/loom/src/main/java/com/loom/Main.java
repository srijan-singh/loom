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
package com.loom;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;

import com.loom.auth.TokenGenerator;
import com.loom.engine.RepoSessionGit;
import com.loom.engine.StartupReconciler;
import com.loom.engine.StateManager;
import com.loom.engine.WorkflowEngine;
import com.loom.engine.WorktreeManager;
import com.loom.engine.agent.AgentConnection;
import com.loom.engine.agent.AgentNodeExecutor;
import com.loom.engine.graph.GraphResolver;
import com.loom.storage.DatabaseManager;
import com.loom.storage.LegacyDatabaseImport;
import com.loom.storage.repository.AgentExecutionRepository;
import com.loom.storage.repository.AgentRepository;
import com.loom.storage.repository.SessionMessageRepository;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkflowRepository;
import com.loom.storage.repository.WorkspaceKnowledgeRepository;
import com.loom.storage.repository.WorkspaceRepository;
import com.loom.transport.LocalServer;
import com.loom.transport.SSEManager;

@Slf4j
// Main is the composition root: it instantiates every repository by design.
@SuppressWarnings("checkstyle:ClassDataAbstractionCoupling")
public class Main {
    /** Held for the life of the process; the OS releases the lock when the process dies. */
    private static FileChannel engineLock;

    public static void main(String[] args) {
        int port = LoomEnv.LOOM_PORT.getInt();
        String agentType = argValue(args, "--agent-type");
        String agentPath = argValue(args, "--agent-path");
        boolean agentRequested = agentType != null || agentPath != null;
        if (agentRequested) {
            try {
                agentType = requireOpenCode(agentType);
            } catch (IllegalArgumentException e) {
                log.error("{}; exiting", e.getMessage());
                System.exit(1);
            }
        }

        // Before anything touches the database: startup recovery settles whatever is RUNNING,
        // which would wreck the work of a second engine that is still alive.
        if (!acquireEngineLock(Path.of(System.getProperty("user.home"), ".loom"))) {
            log.error("Another Loom engine is already running; exiting");
            System.exit(1);
        }

        // Storage
        String importDb = LoomEnv.LOOM_IMPORT_DB_PATH.get();
        if (importDb != null) {
            try {
                LegacyDatabaseImport.run(
                        Path.of(importDb), Path.of(LoomEnv.LOOM_DB_PATH.getString()));
            } catch (IOException | SQLException e) {
                log.error("Could not import the database {}; exiting", importDb, e);
                System.exit(1);
            }
        }
        DatabaseManager db = new DatabaseManager();

        AgentRepository agentRepo = new AgentRepository(db);
        WorkflowRepository workflowRepo = new WorkflowRepository(db);
        WorkspaceRepository workspaceRepo = new WorkspaceRepository(db);
        SessionRepository sessionRepo = new SessionRepository(db);
        AgentExecutionRepository execRepo = new AgentExecutionRepository(db);
        WorkspaceKnowledgeRepository knowledgeRepo = new WorkspaceKnowledgeRepository(db);
        SessionMessageRepository messageRepo = new SessionMessageRepository(db);

        // Coding agent: built here, connected in the background once the server is up;
        // progress is reported on /health.
        AgentConnection agentConnection = null;
        if (agentRequested) {
            agentConnection = AgentConnection.create(agentType, agentPath);
            Runtime.getRuntime().addShutdownHook(new Thread(agentConnection::close));
        }

        // Engine
        WorktreeManager worktreeManager =
                new WorktreeManager(Path.of(System.getProperty("user.home"), ".loom").toString());
        // Executions the previous process left RUNNING can never finish; settle them first.
        new StartupReconciler(execRepo, sessionRepo, worktreeManager).reconcile();

        // The repository agents work in and worker worktrees branch from: LOOM_REPO_ROOT, else the
        // launch directory, and either way it must be a git work tree.
        String repoRoot =
                WorktreeManager.resolveRepoRoot(
                                LoomEnv.LOOM_REPO_ROOT.getOrDefault(System.getProperty("user.dir")))
                        .orElse(null);
        if (repoRoot == null) {
            log.warn("No git repository selected (LOOM_REPO_ROOT); agent nodes cannot run");
        }

        SSEManager sseManager = new SSEManager();
        AgentNodeExecutor agentNodeExecutor =
                new AgentNodeExecutor(
                        agentConnection == null ? null : agentConnection.backend(),
                        sseManager,
                        knowledgeRepo,
                        execRepo,
                        sessionRepo,
                        agentRepo);
        agentNodeExecutor.withWorktreeManager(worktreeManager).withRepoRoot(repoRoot);
        if (agentConnection != null) {
            // Work is only accepted once the connection, and any model check, has settled.
            agentNodeExecutor.withReadiness(agentConnection::notReadyReason);
        }

        GraphResolver graphResolver = new GraphResolver();
        StateManager stateManager = new StateManager(execRepo);
        WorkflowEngine workflowEngine =
                new WorkflowEngine(
                        agentNodeExecutor,
                        stateManager,
                        graphResolver,
                        sessionRepo,
                        workflowRepo,
                        execRepo,
                        sseManager,
                        knowledgeRepo,
                        messageRepo);

        // Auth - one token per launch, handed to Flutter via stdout
        String token = TokenGenerator.generateToken();

        // Transport
        LocalServer localServer =
                new LocalServer(
                        token,
                        sseManager,
                        workflowEngine,
                        agentRepo,
                        sessionRepo,
                        execRepo,
                        workflowRepo,
                        workspaceRepo,
                        knowledgeRepo,
                        graphResolver);

        localServer.withMessageRepository(messageRepo);
        if (repoRoot != null) {
            localServer.withSessionGit(new RepoSessionGit(worktreeManager, repoRoot));
        }
        if (agentConnection != null) {
            localServer.withAgentConnection(agentConnection);
            agentConnection.start(hasFlag(args, "--verify-agent"));
        }

        localServer.start(port);
        // Announce both port and token on stdout so the Flutter shell can read them.
        // CAUTION: These two lines are part of the process-launch protocol - do not re-order them.
        System.out.println("LOOM_PORT=" + port);
        System.out.println("LOOM_TOKEN=" + token);
        System.out.flush();
    }

    /** Takes the engine's exclusive lock in {@code dir}; {@code false} if another one holds it. */
    private static boolean acquireEngineLock(Path dir) {
        try {
            Files.createDirectories(dir);
            FileChannel channel =
                    FileChannel.open(
                            dir.resolve("engine.lock"),
                            StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE);
            FileLock lock = channel.tryLock();
            if (lock == null) {
                channel.close();
                return false;
            }
            engineLock = channel;
            return true;
        } catch (java.nio.channels.OverlappingFileLockException e) {
            return false;
        } catch (IOException e) {
            // Without the lock a second engine could run recovery over this one's work.
            throw new IllegalStateException("Could not take the engine lock in " + dir, e);
        }
    }

    private static boolean hasFlag(String[] args, String flag) {
        for (String arg : args) {
            if (flag.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the value following {@code flag} in {@code args}, or {@code null} if the flag is
     * absent.
     *
     * @throws IllegalArgumentException if the flag is present without a value (last argument, or
     *     followed by another flag)
     */
    static String argValue(String[] args, String flag) {
        for (int i = 0; i < args.length; i++) {
            if (flag.equals(args[i])) {
                if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                    throw new IllegalArgumentException("Missing value for " + flag);
                }
                return args[i + 1];
            }
        }
        return null;
    }

    /**
     * Loom V1 drives OpenCode only (D-016). A missing type with a path means OpenCode.
     *
     * @return {@code "opencode"}
     * @throws IllegalArgumentException for any other agent type
     */
    static String requireOpenCode(String agentType) {
        if (agentType == null || "opencode".equals(agentType)) {
            return "opencode";
        }
        throw new IllegalArgumentException(
                "Unsupported agent type '" + agentType + "': Loom supports OpenCode only");
    }
}
