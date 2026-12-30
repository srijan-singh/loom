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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Where a session's agents work on disk. A session gets one git worktree on its own branch, so the
 * user's checkout is never edited; sequential nodes work in it directly. Parallel workers get a
 * worktree each, branched from the session's, and their work is merged back into the session's
 * branch after each batch.
 *
 * <p>Without a git repository and a {@link WorktreeManager} nothing is isolated: sessions have no
 * worktree and parallel nodes are refused.
 */
@Slf4j
public class SessionWorkspaces {

    /** What merging a batch of worker branches into the session's branch did. */
    public record MergeReport(List<String> merged, Map<String, String> notMerged) {

        /** Text for the supervisor; empty when there was nothing to merge. */
        public String describe() {
            if (merged.isEmpty() && notMerged.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            if (!merged.isEmpty()) {
                sb.append("Merged into the shared workspace: ")
                        .append(String.join(", ", merged))
                        .append("\n");
            }
            notMerged.forEach(
                    (node, why) ->
                            sb.append("NOT merged: ")
                                    .append(node)
                                    .append(" - ")
                                    .append(why)
                                    .append("\n"));
            return sb.toString().strip();
        }
    }

    private static final class Workspace {
        private final WorktreeManager.SessionWorktree tree;

        /** Worker node id → branch holding its work, in the order the workers ended. */
        private final Map<String, String> workerBranches = new LinkedHashMap<>();

        /** Worker node id → worktree kept because its work could not be saved. */
        private final Map<String, String> unsaved = new LinkedHashMap<>();

        Workspace(WorktreeManager.SessionWorktree tree) {
            this.tree = tree;
        }
    }

    private final ConcurrentHashMap<String, Workspace> open = new ConcurrentHashMap<>();

    /** Node worktree path → the commit it was created at. */
    private final ConcurrentHashMap<String, String> nodeBases = new ConcurrentHashMap<>();

    private volatile WorktreeManager manager;
    private volatile String repoRoot;

    public void setManager(WorktreeManager manager) {
        this.manager = manager;
    }

    public void setRepoRoot(String repoRoot) {
        this.repoRoot = repoRoot;
    }

    /** The git repository agents work in, or {@code null} when none was selected. */
    public String repoRoot() {
        return repoRoot;
    }

    /**
     * Opens the session's worktree. Does nothing when no repository or manager is configured; nodes
     * then fail with their own, clearer message.
     *
     * @throws IllegalStateException if the worktree cannot be created
     */
    public void open(String sessionId) {
        WorktreeManager m = manager;
        String repo = repoRoot;
        if (m == null || repo == null) {
            return;
        }
        try {
            open.put(sessionId, new Workspace(m.createSession(sessionId, repo)));
        } catch (WorktreeManager.WorktreeException e) {
            throw new IllegalStateException(
                    "could not create a worktree for the session: " + e.getMessage(), e);
        }
    }

    /** The directory the session's sequential nodes work in, or {@code null} if none is open. */
    public String directoryFor(String sessionId) {
        Workspace ws = open.get(sessionId);
        return ws == null ? null : ws.tree.path();
    }

    /** Whether a worktree directory is still on disk. */
    public boolean worktreeExists(String worktreePath) {
        WorktreeManager m = manager;
        return m != null && m.exists(worktreePath);
    }

    /**
     * A new worktree for one attempt of a parallel node, branched from the session's current state.
     *
     * @throws IllegalStateException when isolation cannot be provided
     */
    public String createNodeWorktree(String sessionId, String nodeId, String executionId) {
        return createNodeWorktree(sessionId, nodeId, executionId, path -> {});
    }

    /**
     * Same as {@link #createNodeWorktree(String, String, String)}; {@code onCreated} receives the
     * directory as soon as it exists, so the caller can persist it before anything else can fail
     * and startup recovery can find a checkout that initialization could not remove.
     */
    public String createNodeWorktree(
            String sessionId, String nodeId, String executionId, Consumer<String> onCreated) {
        WorktreeManager m = manager;
        String repo = repoRoot;
        if (m == null || repo == null) {
            throw new IllegalStateException(
                    "node "
                            + nodeId
                            + " needs an isolated worktree, but no git repository is selected");
        }
        Workspace ws = open.get(sessionId);
        try {
            String path;
            if (ws == null) {
                path = m.create(nodeId, executionId, repo);
            } else {
                // Branch from what the session has so far, including edits not yet committed.
                synchronized (ws) {
                    m.commitAll(ws.tree.path(), "Loom: state before " + nodeId);
                    path = m.create(nodeId, executionId, ws.tree.path());
                }
            }
            try {
                onCreated.accept(path);
                nodeBases.put(path, m.head(path));
            } catch (WorktreeManager.WorktreeException | RuntimeException e) {
                if (!m.cleanup(path)) {
                    log.error("Worktree {} could not be removed and is kept for recovery", path);
                }
                throw e;
            }
            return path;
        } catch (WorktreeManager.WorktreeException e) {
            throw new IllegalStateException(
                    "could not create a worktree for node " + nodeId + ": " + e.getMessage(), e);
        }
    }

    /**
     * Saves a node worktree's work on a branch and removes the directory; keeps the directory when
     * the work cannot be saved. The branch is remembered for {@link #mergeWorkerWork}.
     */
    public void removeNodeWorktree(String sessionId, String nodeId, String worktreePath) {
        retire(sessionId, nodeId, worktreePath);
    }

    /**
     * Saves and removes a node worktree left by an earlier attempt of a node that is running again.
     * Its branch is kept for the user but is not offered for merging: the new attempt's work
     * supersedes it.
     */
    public void removeEarlierAttempt(String worktreePath) {
        retire(null, null, worktreePath);
    }

    private void retire(String sessionId, String nodeId, String worktreePath) {
        WorktreeManager m = manager;
        if (m == null) {
            return;
        }
        // A timed-out node is interrupted; git must still be able to save its work.
        boolean interrupted = Thread.interrupted();
        Workspace ws = sessionId == null ? null : open.get(sessionId);
        try {
            Optional<String> branch = m.preserve(worktreePath, nodeBases.get(worktreePath));
            branch.ifPresent(
                    b -> {
                        log.info("Work from {} kept on branch {}", worktreePath, b);
                        if (ws != null) {
                            synchronized (ws) {
                                ws.workerBranches.put(nodeId, b);
                            }
                        }
                    });
            if (!m.cleanup(worktreePath)) {
                log.error("Worktree {} could not be removed and is kept", worktreePath);
            }
            nodeBases.remove(worktreePath);
        } catch (WorktreeManager.WorktreeException e) {
            log.error(
                    "Could not preserve work in {}; keeping the worktree for recovery: {}",
                    worktreePath,
                    e.getMessage());
            if (ws != null) {
                synchronized (ws) {
                    ws.unsaved.put(nodeId, worktreePath);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Merges the saved work of the workers that ended since the last call into the session's
     * branch, in the order they ended. Only workers in {@code completed} are merged; a worker that
     * failed, or whose work conflicts with what is already merged, keeps its branch for the user.
     */
    public MergeReport mergeWorkerWork(String sessionId, Set<String> completed) {
        List<String> merged = new ArrayList<>();
        Map<String, String> notMerged = new LinkedHashMap<>();
        Workspace ws = open.get(sessionId);
        WorktreeManager m = manager;
        if (ws == null || m == null) {
            return new MergeReport(merged, notMerged);
        }
        boolean interrupted = Thread.interrupted();
        try {
            synchronized (ws) {
                Map<String, String> branches = new LinkedHashMap<>(ws.workerBranches);
                ws.workerBranches.clear();
                ws.unsaved.forEach(
                        (node, path) ->
                                notMerged.put(
                                        node,
                                        "its work could not be saved; the worktree is kept at "
                                                + path));
                ws.unsaved.clear();
                try {
                    m.commitAll(ws.tree.path(), "Loom: state before merging workers");
                    for (Map.Entry<String, String> e : branches.entrySet()) {
                        String node = e.getKey();
                        String branch = e.getValue();
                        if (!completed.contains(node)) {
                            notMerged.put(
                                    node,
                                    "the worker did not complete; its work is on branch " + branch);
                        } else if (m.merge(ws.tree.path(), branch)) {
                            merged.add(node);
                        } else {
                            notMerged.put(
                                    node,
                                    "its changes conflict with work already merged; they are on branch "
                                            + branch);
                        }
                    }
                } catch (WorktreeManager.WorktreeException ex) {
                    log.error(
                            "Could not merge worker work for session {}: {}",
                            sessionId,
                            ex.getMessage());
                    branches.forEach(
                            (node, branch) -> {
                                if (!merged.contains(node)) {
                                    notMerged.putIfAbsent(
                                            node,
                                            "merging failed; its work is on branch " + branch);
                                }
                            });
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return new MergeReport(merged, notMerged);
    }

    /**
     * Closes the session's worktree. The session's work stays on its branch; a session that changed
     * nothing leaves no branch. Safe to call when nothing is open.
     *
     * @return the branch holding the session's work, or empty when there is none
     */
    public Optional<String> close(String sessionId) {
        Workspace ws = open.remove(sessionId);
        WorktreeManager m = manager;
        if (ws == null || m == null) {
            return Optional.empty();
        }
        boolean interrupted = Thread.interrupted();
        try {
            return m.finishSession(ws.tree);
        } catch (WorktreeManager.WorktreeException e) {
            log.error(
                    "Could not close the worktree of session {}; it is kept at {}: {}",
                    sessionId,
                    ws.tree.path(),
                    e.getMessage());
            // The worktree is kept as it is; startup recovery settles it and finds the branch.
            return Optional.empty();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
