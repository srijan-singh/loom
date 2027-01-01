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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Manages git worktrees. Each session gets one on its own branch, so the user's checkout is never
 * edited. Parallel SUPERVISOR worker nodes get a further worktree each, branched from the
 * session's, so they can write files without interfering with siblings; a worktree kept after a
 * failed attempt never blocks the next one.
 *
 * <p>Sequential nodes work directly in the session's worktree.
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

    /** A session's own worktree, on its own branch, that the session's nodes work in. */
    public record SessionWorktree(String path, String branch) {}

    /**
     * Creates the session's worktree on a new branch {@code loom/session-<sessionId>} cut from the
     * repository's current HEAD. The user's checkout is never touched; the session's result is the
     * branch.
     */
    public SessionWorktree createSession(String sessionId, String repoPath)
            throws WorktreeException {
        Path path = worktreeRoot.resolve("session-" + sessionId);
        String branch = "loom/session-" + sessionId;
        try {
            Files.createDirectories(worktreeRoot);
        } catch (IOException e) {
            throw new WorktreeException(
                    "Failed to create worktree root directory: " + worktreeRoot, e);
        }
        git(Paths.get(repoPath), "worktree", "add", "-b", branch, path.toString(), "HEAD");
        try {
            // Remembered so that, whatever the agent did to the branch, "no work" means "the tip
            // is still where it was cut"; git drops this setting together with the branch.
            git(
                    Paths.get(repoPath),
                    "config",
                    "branch." + branch + ".loomBase",
                    git(path, "rev-parse", "HEAD").strip());
        } catch (WorktreeException e) {
            // A half-made session must not be left behind for open() to run in.
            try {
                git(Paths.get(repoPath), "worktree", "remove", "--force", path.toString());
                git(Paths.get(repoPath), "branch", "-D", branch);
            } catch (WorktreeException cleanupFailure) {
                log.error(
                        "WorktreeManager: could not remove the half-created session worktree {}: {}",
                        path,
                        cleanupFailure.getMessage());
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
        log.info("WorktreeManager: created session worktree {} on branch {}", path, branch);
        return new SessionWorktree(path.toString(), branch);
    }

    /**
     * Commits everything in the worktree (including untracked files) to its current branch.
     *
     * @return {@code true} if a commit was made, {@code false} if there was nothing to commit
     */
    public boolean commitAll(String worktreePath, String message) throws WorktreeException {
        Path dir = owned(worktreePath);
        if (git(dir, "status", "--porcelain", "--untracked-files=all").isBlank()) {
            return false;
        }
        commit(dir, message);
        return true;
    }

    /**
     * Merges {@code branch} into the branch checked out in the worktree. A merge that cannot be
     * completed (conflicts) is aborted and leaves the worktree as it was.
     *
     * @return {@code true} if merged, {@code false} if it was aborted
     */
    public boolean merge(String worktreePath, String branch) throws WorktreeException {
        Path dir = owned(worktreePath);
        try {
            git(
                    dir,
                    "-c",
                    "user.name=Loom",
                    "-c",
                    "user.email=loom@localhost",
                    "merge",
                    "--no-ff",
                    "--no-verify",
                    "-m",
                    "Loom: merge " + branch,
                    branch);
            return true;
        } catch (WorktreeException e) {
            log.warn("WorktreeManager: merging {} failed, aborting: {}", branch, e.getMessage());
            try {
                git(dir, "merge", "--abort");
            } catch (WorktreeException ignored) {
                // nothing to abort: the merge never started
            }
            return false;
        }
    }

    /**
     * Ends a session's worktree: commits what is left, removes the directory and, when the session
     * changed nothing, its branch too.
     *
     * @return the branch holding the session's work, or empty when there is none
     */
    public Optional<String> finishSession(SessionWorktree session) throws WorktreeException {
        return settle(
                owned(session.path()),
                session.branch(),
                "Loom: final state of " + session.branch());
    }

    /**
     * Settles a session worktree an earlier engine process left behind (it crashed or was stopped
     * mid-session): whatever its agents had written is committed to the session's branch and the
     * directory is removed.
     *
     * @return the branch holding the session's work, or empty when there was no worktree or the
     *     session had changed nothing
     */
    public Optional<String> recoverSession(String sessionId) throws WorktreeException {
        Path dir = worktreeRoot.resolve("session-" + sessionId);
        if (!Files.isDirectory(dir)) {
            // Removed by an earlier run whose branch may not have reached the session record.
            try {
                Path marker = branchMarker(dir);
                if (!Files.isRegularFile(marker)) {
                    return Optional.empty();
                }
                String content = Files.readString(marker);
                // The repository path follows the first newline and may itself contain newlines.
                int split = content.indexOf('\n');
                String recorded = (split < 0 ? content : content.substring(0, split)).strip();
                String repo = split < 0 ? "" : content.substring(split + 1);
                // An interrupted cleanup can leave a marker for a branch that is already gone.
                if (recorded.isEmpty() || !branchExists(repo, recorded)) {
                    Files.deleteIfExists(marker);
                    return Optional.empty();
                }
                return Optional.of(recorded);
            } catch (IOException e) {
                throw new WorktreeException(
                        "Cannot read the branch marker of session " + sessionId, e);
            }
        }
        String branch = "loom/session-" + sessionId;
        return settle(dir, branch, "Loom: state of " + branch + " when the engine stopped");
    }

    /**
     * Forgets the branch marker of a session once its branch is saved in the session record, so
     * that {@link #recoverSession} stops reporting it.
     */
    public void clearSessionMarker(String sessionId) {
        try {
            Files.deleteIfExists(branchMarker(worktreeRoot.resolve("session-" + sessionId)));
        } catch (IOException e) {
            log.warn("WorktreeManager: could not remove the marker of session {}", sessionId, e);
        }
    }

    /** The file that remembers a session's branch once its worktree directory is gone. */
    private Path branchMarker(Path sessionDir) {
        return worktreeRoot.resolve(sessionDir.getFileName() + ".branch");
    }

    /**
     * Commits what is left in a session worktree and removes it. If the agent moved the worktree
     * off the session's branch (a detached HEAD, or another branch), the commits made there are
     * kept too and that branch is the one reported.
     */
    private Optional<String> settle(Path dir, String branch, String message)
            throws WorktreeException {
        commit(dir, message, true);
        Path repo = mainWorktree(dir);
        Path marker = branchMarker(dir);
        String stray = null;
        if (!git(dir, "rev-parse", "HEAD")
                .strip()
                .equals(git(repo, "rev-parse", "refs/heads/" + branch).strip())) {
            stray = currentBranch(dir);
            if (stray == null) {
                // A branch made for this HEAD by an earlier settle that was interrupted.
                stray = recordedBranchAtHead(dir, repo, branch, marker);
            }
            if (stray == null && hasUnreferencedCommits(dir)) {
                stray = branch + "-head-" + System.currentTimeMillis();
                writeMarker(marker, stray, repo); // before the branch, so a restart finds it
                git(dir, "branch", stray, "HEAD");
                log.warn(
                        "WorktreeManager: {} left its branch; its commits are kept on {}",
                        dir,
                        stray);
            }
        }
        boolean ownHoldsWork = branchHoldsWork(repo, branch);
        String result = stray != null ? stray : (ownHoldsWork ? branch : null);
        // The outcome is recorded before the directory goes: the branch is then always findable,
        // by this file if the engine stops before the session record has it, and a session that
        // changed nothing leaves no marker for a restart to report.
        if (result != null) {
            writeMarker(marker, result, repo);
        } else {
            try {
                Files.deleteIfExists(marker);
            } catch (IOException e) {
                throw new WorktreeException("Cannot remove the branch marker " + marker, e);
            }
        }
        if (!cleanup(dir.toString())) {
            return Optional.of(result != null ? result : branch); // kept; details were logged
        }
        if (!ownHoldsWork) {
            git(repo, "branch", "-D", branch);
        }
        return Optional.ofNullable(result);
    }

    /**
     * Whether the marker's branch still exists in the repository the marker names. Only a
     * successful query that finds no such branch answers false; a failed one is thrown.
     */
    private static boolean branchExists(String repo, String branch) throws WorktreeException {
        if (repo.isEmpty()) {
            return false;
        }
        String ref = "refs/heads/" + branch;
        return git(Paths.get(repo), "for-each-ref", "--format=%(refname)", ref).strip().equals(ref);
    }

    /** The marker holds the branch, then the repository that has it. */
    private static void writeMarker(Path marker, String branch, Path repo)
            throws WorktreeException {
        try {
            Files.writeString(marker, branch + "\n" + repo);
        } catch (IOException e) {
            throw new WorktreeException("Cannot write the branch marker " + marker, e);
        }
    }

    /** The branch the marker names, if it exists and points at the worktree's HEAD. */
    private static String recordedBranchAtHead(Path dir, Path repo, String branch, Path marker)
            throws WorktreeException {
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        try {
            String recorded = Files.readString(marker).lines().findFirst().orElse("").strip();
            if (recorded.equals(branch)) {
                return null;
            }
            return git(repo, "rev-parse", "--verify", "-q", "refs/heads/" + recorded)
                            .strip()
                            .equals(git(dir, "rev-parse", "HEAD").strip())
                    ? recorded
                    : null;
        } catch (IOException e) {
            throw new WorktreeException("Cannot read the branch marker " + marker, e);
        } catch (WorktreeException e) {
            return null; // the recorded branch was never created
        }
    }

    /** The branch checked out in the worktree, or null when HEAD is detached. */
    private static String currentBranch(Path dir) {
        try {
            return git(dir, "symbolic-ref", "--short", "-q", "HEAD").strip();
        } catch (WorktreeException e) {
            return null;
        }
    }

    private static boolean hasUnreferencedCommits(Path dir) throws WorktreeException {
        return !"0"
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
    }

    /**
     * Whether the branch's tip has moved from where it was cut. A branch with no recorded starting
     * point is taken to hold work.
     */
    private boolean branchHoldsWork(Path repo, String branch) throws WorktreeException {
        String base;
        try {
            base = git(repo, "config", "--get", "branch." + branch + ".loomBase").strip();
        } catch (WorktreeException e) {
            return true;
        }
        return !base.equals(git(repo, "rev-parse", "refs/heads/" + branch).strip());
    }

    /**
     * The {@code loom/*} branches of {@code repo} that belong to a session: its own branch (and any
     * {@code -head-} branch made when an agent left it) and the branches that preserved the work of
     * its executions' worktrees.
     */
    public List<String> sessionBranches(String repo, String sessionId, List<String> executionIds)
            throws WorktreeException {
        String own = "loom/session-" + sessionId;
        List<String> prefixes = new ArrayList<>();
        prefixes.add(own + "-");
        executionIds.forEach(id -> prefixes.add("loom/" + id + "-"));
        return git(Paths.get(repo), "for-each-ref", "--format=%(refname:short)", "refs/heads/loom/")
                .lines()
                .filter(b -> b.equals(own) || prefixes.stream().anyMatch(b::startsWith))
                .toList();
    }

    /**
     * Preserves any uncommitted or unreferenced work in the session's existing worktrees onto
     * {@code loom/*} branches so pre-delete checks see it and removal does not discard it.
     */
    public void preserveSession(String sessionId, List<String> executionIds)
            throws WorktreeException {
        try {
            for (Path dir : sessionWorktreeDirs(sessionId, executionIds)) {
                preserve(dir.toString());
            }
        } catch (IOException e) {
            throw new WorktreeException(
                    "Could not inspect worktrees for session " + sessionId + ": " + e.getMessage(),
                    e);
        }
    }

    private List<Path> sessionWorktreeDirs(String sessionId, List<String> executionIds)
            throws IOException {
        if (!Files.isDirectory(worktreeRoot)) {
            return List.of();
        }
        String own = "session-" + sessionId;
        try (Stream<Path> entries = Files.list(worktreeRoot)) {
            return entries.filter(
                            dir -> {
                                String name = dir.getFileName().toString();
                                boolean mine =
                                        name.equals(own)
                                                || executionIds.stream()
                                                        .anyMatch(id -> name.startsWith(id + "-"));
                                return mine && Files.isDirectory(dir);
                            })
                    .toList();
        }
    }

    /** Those of {@code branches} that git does not consider merged into the repository's HEAD. */
    public List<String> unmergedBranches(String repo, List<String> branches)
            throws WorktreeException {
        if (branches.isEmpty()) {
            return List.of();
        }
        Set<String> unmerged =
                git(Paths.get(repo), "branch", "--no-merged", "HEAD", "--format=%(refname:short)")
                        .lines()
                        .collect(Collectors.toSet());
        return branches.stream().filter(unmerged::contains).toList();
    }

    /**
     * Removes what a session left in git: its worktree directories (the session's own and those of
     * its executions), its branch marker, then {@code branches}. Branches are deleted whatever
     * their merge state, so callers check {@link #unmergedBranches} first.
     *
     * @return what could not be removed (directories and branches), empty when nothing is left
     */
    public List<String> removeSession(
            String repo, String sessionId, List<String> executionIds, List<String> branches) {
        List<String> left = new ArrayList<>();
        String own = "session-" + sessionId;
        try {
            for (Path dir : sessionWorktreeDirs(sessionId, executionIds)) {
                if (!removeCleanWorktree(dir.toString())) {
                    left.add(dir.toString());
                }
            }
            Files.deleteIfExists(branchMarker(worktreeRoot.resolve(own)));
        } catch (IOException e) {
            left.add(worktreeRoot.toString());
        }
        try {
            git(Paths.get(repo), "worktree", "prune");
        } catch (WorktreeException e) {
            log.warn("WorktreeManager: worktree prune failed: {}", e.getMessage());
        }
        for (String branch : branches) {
            try {
                git(Paths.get(repo), "branch", "-D", branch);
            } catch (WorktreeException e) {
                log.warn("WorktreeManager: could not delete branch {}: {}", branch, e.getMessage());
                left.add(branch);
            }
        }
        return left;
    }

    /** The commit the worktree's HEAD is at. */
    public String head(String worktreePath) throws WorktreeException {
        return git(owned(worktreePath), "rev-parse", "HEAD").strip();
    }

    private static void commit(Path dir, String message) throws WorktreeException {
        commit(dir, message, false);
    }

    private static void commit(Path dir, String message, boolean onlyIfDirty)
            throws WorktreeException {
        if (onlyIfDirty && git(dir, "status", "--porcelain", "--untracked-files=all").isBlank()) {
            return;
        }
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
                message);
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
        return preserve(worktreePath, null);
    }

    /**
     * Same as {@link #preserve(String)}; given the commit the worktree started at, a HEAD that
     * moved away from it counts as work too, even when a branch the worktree made already
     * references it.
     */
    public Optional<String> preserve(String worktreePath, String baseCommit)
            throws WorktreeException {
        Path dir = owned(worktreePath);
        // Untracked files are requested explicitly: status.showUntrackedFiles=no must not hide
        // them.
        boolean dirty = !git(dir, "status", "--porcelain", "--untracked-files=all").isBlank();
        boolean unreferencedCommits =
                hasUnreferencedCommits(dir)
                        || (baseCommit != null
                                && !baseCommit.equals(git(dir, "rev-parse", "HEAD").strip()));
        if (!dirty && !unreferencedCommits) {
            return Optional.empty();
        }
        String name = dir.getFileName().toString();
        String branch = "loom/" + name + "-" + System.currentTimeMillis();
        git(dir, "checkout", "-b", branch);
        if (dirty) {
            commit(dir, "Loom: work from " + name);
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
        return removeWorktree(worktreePath, true);
    }

    private boolean removeCleanWorktree(String worktreePath) {
        return removeWorktree(worktreePath, false);
    }

    private boolean removeWorktree(String worktreePath, boolean force) {
        try {
            Path dir = owned(worktreePath);
            if (force) {
                git(mainWorktree(dir), "worktree", "remove", "--force", dir.toString());
            } else {
                git(mainWorktree(dir), "worktree", "remove", dir.toString());
            }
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
