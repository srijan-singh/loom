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
package com.loom.engine;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;

/**
 * Manages per-node git worktrees that provide filesystem isolation for parallel SUPERVISOR worker
 * nodes. Each node execution gets its own worktree so it can write files without interfering with
 * sibling nodes running concurrently.
 *
 * <p>Worktrees are only created for SUPERVISOR worker nodes running in parallel; sequential chain
 * nodes share the main working directory and do not need worktrees.
 *
 * <p>Worktree root: {@code <applicationSupportDir>/loom/worktrees/<executionId>-<nodeId>/}
 */
@Slf4j
public class WorktreeManager {

    private static final String WORKTREES_DIR = "worktrees";

    private final Path worktreeRoot;

    /**
     * Constructs a WorktreeManager that places worktrees under the given root directory.
     *
     * @param applicationSupportDir base directory for Loom application data (e.g. {@code ~/.loom}
     *     or the macOS Application Support path). Worktrees will be created under {@code
     *     <applicationSupportDir>/loom/worktrees/}.
     */
    public WorktreeManager(String applicationSupportDir) {
        this.worktreeRoot =
                Paths.get(applicationSupportDir, "loom", WORKTREES_DIR).toAbsolutePath();
    }

    /**
     * Creates a new git worktree for the given node execution. Returns the absolute path of the new
     * worktree.
     *
     * <p>Git is invoked with {@code -C repoPath} so the operation is scoped to the correct
     * repository regardless of the JVM working directory.
     *
     * @param nodeId the workflow node id
     * @param executionId the agent execution id
     * @param repoPath absolute path of the source repository (the directory containing {@code
     *     .git})
     * @return the absolute path of the newly created worktree
     * @throws WorktreeException if the worktree cannot be created
     */
    public String create(String nodeId, String executionId, String repoPath)
            throws WorktreeException {
        String dirName = executionId + "-" + nodeId;
        Path worktreePath = worktreeRoot.resolve(dirName);

        // createDirectories is idempotent: it succeeds even when another concurrent worker
        // created the directory between our existence check and the mkdir call.
        try {
            Files.createDirectories(worktreeRoot);
        } catch (IOException e) {
            throw new WorktreeException(
                    "Failed to create worktree root directory: "
                            + worktreeRoot
                            + ": "
                            + e.getMessage(),
                    e);
        }

        try {
            int exit =
                    new ProcessBuilder(
                                    "git",
                                    "-C",
                                    repoPath,
                                    "worktree",
                                    "add",
                                    "--detach",
                                    worktreePath.toString())
                            .inheritIO()
                            .start()
                            .waitFor();
            if (exit != 0) {
                throw new WorktreeException(
                        "git worktree add exited with code " + exit + " for path " + worktreePath);
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new WorktreeException(
                    "Failed to create worktree at " + worktreePath + ": " + e.getMessage(), e);
        }

        log.info("WorktreeManager: created worktree at {}", worktreePath);
        return worktreePath.toString();
    }

    /**
     * Removes the worktree for the given node execution after it completes or fails.
     *
     * <p>Git is invoked with {@code -C repoPath} so the operation is scoped to the correct
     * repository regardless of the JVM working directory.
     *
     * @param nodeId the workflow node id
     * @param executionId the agent execution id
     * @param repoPath absolute path of the source repository (the directory containing {@code
     *     .git})
     */
    public void cleanup(String nodeId, String executionId, String repoPath) {
        String dirName = executionId + "-" + nodeId;
        Path worktreePath = worktreeRoot.resolve(dirName);

        try {
            int exit =
                    new ProcessBuilder(
                                    "git",
                                    "-C",
                                    repoPath,
                                    "worktree",
                                    "remove",
                                    "--force",
                                    worktreePath.toString())
                            .inheritIO()
                            .start()
                            .waitFor();
            if (exit != 0) {
                log.warn(
                        "WorktreeManager: git worktree remove exited with code {} for path {}",
                        exit,
                        worktreePath);
            } else {
                log.info("WorktreeManager: removed worktree at {}", worktreePath);
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn(
                    "WorktreeManager: failed to remove worktree at {}: {}",
                    worktreePath,
                    e.getMessage());
        }
    }

    /**
     * Returns the path of an existing worktree for the given node execution, for use in crash
     * recovery.
     *
     * @param nodeId the workflow node id
     * @param executionId the agent execution id
     * @return the path if the worktree directory exists, or empty
     */
    public Optional<String> find(String nodeId, String executionId) {
        String dirName = executionId + "-" + nodeId;
        Path worktreePath = worktreeRoot.resolve(dirName);
        if (worktreePath.toFile().isDirectory()) {
            return Optional.of(worktreePath.toString());
        }
        return Optional.empty();
    }

    /** Thrown when a worktree operation fails. */
    public static class WorktreeException extends Exception {
        public WorktreeException(String message) {
            super(message);
        }

        public WorktreeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
