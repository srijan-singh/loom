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
import java.util.UUID;

/**
 * Manages per-node git worktrees that provide filesystem isolation for parallel SUPERVISOR worker
 * nodes. Each node attempt gets its own worktree so it can write files without interfering with
 * sibling nodes running concurrently, and a worktree kept after a failed attempt never blocks the
 * next one.
 *
 * <p>Worktrees are only created for SUPERVISOR worker nodes running in parallel; sequential chain
 * nodes share the main working directory and do not need worktrees.
 *
 * <p>Worktree root: {@code
 * <applicationSupportDir>/loom/worktrees/<executionId>-<nodeId>-<attempt>/}. After creation a
 * worktree is identified by its path (recorded on the execution), which every other operation
 * takes.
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
     * Resolves {@code candidate} to the top-level directory of the git work tree containing it.
     *
     * @return the repository root, or empty when {@code candidate} is not inside a git work tree
     */
    public static Optional<String> resolveRepoRoot(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return Optional.empty();
        }
        try {
            String top = git(Paths.get(candidate), "rev-parse", "--show-toplevel").strip();
            return top.isEmpty() ? Optional.empty() : Optional.of(top);
        } catch (WorktreeException e) {
            log.warn("WorktreeManager: {} is not a git repository: {}", candidate, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Creates a new git worktree for one attempt of the given node execution. Returns the absolute
     * path of the new worktree.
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
        String attempt = UUID.randomUUID().toString().substring(0, 8);
        Path worktreePath = worktreeRoot.resolve(executionId + "-" + nodeId + "-" + attempt);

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

        git(Paths.get(repoPath), "worktree", "add", "--detach", worktreePath.toString());

        log.info("WorktreeManager: created worktree at {}", worktreePath);
        return worktreePath.toString();
    }

    /**
     * Saves the worktree's work onto a branch ({@code loom/<worktree name>-<time>}) so that
     * removing the worktree does not discard it: uncommitted and untracked changes are committed
     * there, and commits made on the detached HEAD that no branch, tag or remote references are
     * kept by the branch.
     *
     * @param worktreePath path returned by {@link #create}
     * @return the branch holding the work, or empty when the worktree has nothing to preserve
     * @throws WorktreeException if the work could not be saved; the worktree must then be kept
     */
    public Optional<String> preserve(String worktreePath) throws WorktreeException {
        Path dir = owned(worktreePath);
        // Untracked files are requested explicitly: status.showUntrackedFiles=no must not hide
        // them.
        boolean dirty = !git(dir, "status", "--porcelain", "--untracked-files=all").isBlank();
        boolean unreferencedCommits =
                !"0"
                        .equals(
                                git(
                                                dir,
                                                "rev-list",
                                                "--count",
                                                "HEAD",
                                                "--not",
                                                "--branches",
                                                "--tags",
                                                "--remotes")
                                        .strip());
        if (!dirty && !unreferencedCommits) {
            return Optional.empty();
        }
        String name = dir.getFileName().toString();
        String branch = "loom/" + name + "-" + System.currentTimeMillis();
        git(dir, "checkout", "-b", branch);
        if (dirty) {
            git(dir, "add", "-A");
            git(
                    dir,
                    "-c",
                    "user.name=Loom",
                    "-c",
                    "user.email=loom@localhost",
                    "commit",
                    "--no-verify",
                    "-m",
                    "Loom: work from " + name);
        }
        log.info("WorktreeManager: preserved work from {} on branch {}", dir, branch);
        return Optional.of(branch);
    }

    /**
     * Removes the worktree after its work was preserved. The source repository is read from the
     * worktree itself, so recovery after a restart needs no repository path.
     *
     * @param worktreePath path returned by {@link #create}
     * @return {@code true} if the worktree is gone; {@code false} if it was kept (details logged)
     */
    public boolean cleanup(String worktreePath) {
        try {
            Path dir = owned(worktreePath);
            git(mainWorktree(dir), "worktree", "remove", "--force", dir.toString());
            log.info("WorktreeManager: removed worktree at {}", dir);
            return true;
        } catch (WorktreeException e) {
            log.warn(
                    "WorktreeManager: could not remove worktree at {}: {}",
                    worktreePath,
                    e.getMessage());
            return false;
        }
    }

    /** Whether the worktree directory still exists, for use in crash recovery. */
    public boolean exists(String worktreePath) {
        try {
            return Files.isDirectory(owned(worktreePath));
        } catch (WorktreeException e) {
            return false;
        }
    }

    /** The checkout of the repository the worktree was created from (git lists it first). */
    private static Path mainWorktree(Path worktree) throws WorktreeException {
        // NUL-delimited, so a path with a newline or trailing space is read exactly as written.
        for (String record : git(worktree, "worktree", "list", "--porcelain", "-z").split("\0")) {
            if (record.startsWith("worktree ")) {
                return Paths.get(record.substring("worktree ".length()));
            }
        }
        throw new WorktreeException("No source repository found for worktree " + worktree);
    }

    /** The path as a directory inside this manager's root; anything else is refused. */
    private Path owned(String worktreePath) throws WorktreeException {
        Path path = Paths.get(worktreePath).toAbsolutePath().normalize();
        if (!path.startsWith(worktreeRoot) || path.equals(worktreeRoot)) {
            throw new WorktreeException("Not a Loom worktree: " + worktreePath);
        }
        return path;
    }

    /** Runs git in {@code dir} and returns its output; a non-zero exit is a failure. */
    private static String git(Path dir, String... args) throws WorktreeException {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = dir.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            if (process.waitFor() != 0) {
                throw new WorktreeException(
                        "git " + String.join(" ", args) + " failed in " + dir + ": " + output);
            }
            return output;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new WorktreeException(
                    "git " + String.join(" ", args) + " failed in " + dir + ": " + e.getMessage(),
                    e);
        }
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
