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

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs against real git repositories. */
class SessionWorkspacesTest {

    @TempDir Path tmp;

    private Path repo;
    private SessionWorkspaces workspaces;

    @BeforeEach
    void setUp() throws Exception {
        repo = Files.createDirectory(tmp.resolve("repo"));
        git(repo, "init", "-b", "main");
        Files.writeString(repo.resolve("a.txt"), "base\n");
        git(repo, "add", "-A");
        git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-m", "init");

        workspaces = new SessionWorkspaces();
        workspaces.setManager(new WorktreeManager(tmp.resolve("wt").toString()));
        workspaces.setRepoRoot(repo.toString());
    }

    private static String git(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = dir.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as(out).isZero();
        return out;
    }

    /** Runs one parallel worker that writes {@code content} to {@code file}, then ends it. */
    private void runWorker(String node, String file, String content) throws Exception {
        String dir = workspaces.createNodeWorktree("s1", node, "exec-" + node);
        Files.writeString(Path.of(dir).resolve(file), content);
        workspaces.removeNodeWorktree("s1", node, dir);
        assertThat(Files.exists(Path.of(dir))).isFalse();
    }

    @Test
    void sessionWorksOnItsOwnBranchAndLeavesTheCheckoutAlone() throws Exception {
        workspaces.open("s1");
        Path dir = Path.of(workspaces.directoryFor("s1"));
        assertThat(dir).isNotEqualTo(repo);
        Files.writeString(dir.resolve("new.txt"), "from the agent\n");

        Optional<String> branch = workspaces.close("s1");

        assertThat(branch).contains("loom/session-s1");
        assertThat(Files.exists(dir)).isFalse();
        assertThat(Files.exists(repo.resolve("new.txt"))).isFalse();
        assertThat(git(repo, "show", "loom/session-s1:new.txt")).isEqualTo("from the agent\n");
    }

    @Test
    void sessionThatChangedNothingLeavesNoBranch() throws Exception {
        workspaces.open("s1");

        assertThat(workspaces.close("s1")).isEmpty();
        assertThat(git(repo, "branch", "--list", "loom/*")).isBlank();
    }

    @Test
    void sessionLeftBehindByACrashKeepsItsWorkOnItsBranch() throws Exception {
        workspaces.open("s1");
        Path dir = Path.of(workspaces.directoryFor("s1"));
        Files.writeString(dir.resolve("new.txt"), "written before the crash\n");
        // the engine dies here: close() is never called

        Optional<String> branch =
                new WorktreeManager(tmp.resolve("wt").toString()).recoverSession("s1");

        assertThat(branch).contains("loom/session-s1");
        assertThat(Files.exists(dir)).isFalse();
        assertThat(git(repo, "show", "loom/session-s1:new.txt"))
                .isEqualTo("written before the crash\n");
    }

    @Test
    void untouchedSessionLeftBehindByACrashLeavesNothing() throws Exception {
        workspaces.open("s1");
        Path dir = Path.of(workspaces.directoryFor("s1"));

        Optional<String> branch =
                new WorktreeManager(tmp.resolve("wt").toString()).recoverSession("s1");

        assertThat(branch).isEmpty();
        assertThat(Files.exists(dir)).isFalse();
        assertThat(git(repo, "branch", "--list", "loom/*")).isBlank();
        assertThat(new WorktreeManager(tmp.resolve("wt").toString()).recoverSession("s1"))
                .isEmpty();
    }

    @Test
    void markerOfADeletedSessionBranchIsNotRecovered() throws Exception {
        workspaces.open("s1");
        Files.writeString(Path.of(workspaces.directoryFor("s1")).resolve("new.txt"), "x\n");
        assertThat(workspaces.close("s1")).contains("loom/session-s1");
        WorktreeManager manager = new WorktreeManager(tmp.resolve("wt").toString());
        assertThat(manager.recoverSession("s1")).contains("loom/session-s1");

        // the cleanup that was interrupted had already deleted the branch
        git(repo, "branch", "-D", "loom/session-s1");

        assertThat(manager.recoverSession("s1")).isEmpty();
        assertThat(manager.recoverSession("s1")).isEmpty();
    }

    @Test
    void withoutARepositoryNothingIsOpened() {
        SessionWorkspaces none = new SessionWorkspaces();

        none.open("s1");

        assertThat(none.directoryFor("s1")).isNull();
        assertThat(none.close("s1")).isEmpty();
    }

    @Test
    void workerStartsFromTheSessionsUncommittedState() throws Exception {
        workspaces.open("s1");
        Files.writeString(Path.of(workspaces.directoryFor("s1")).resolve("plan.txt"), "step 1\n");

        String worker = workspaces.createNodeWorktree("s1", "w1", "exec-w1");

        assertThat(Files.readString(Path.of(worker).resolve("plan.txt"))).isEqualTo("step 1\n");
        workspaces.removeNodeWorktree("s1", "w1", worker);
        workspaces.close("s1");
    }

    @Test
    void completedWorkersWorkIsMergedIntoTheSession() throws Exception {
        workspaces.open("s1");
        runWorker("w1", "one.txt", "1\n");
        runWorker("w2", "two.txt", "2\n");

        SessionWorkspaces.MergeReport report =
                workspaces.mergeWorkerWork("s1", Set.of("w1", "w2"));

        assertThat(report.merged()).containsExactly("w1", "w2");
        assertThat(report.notMerged()).isEmpty();
        Path session = Path.of(workspaces.directoryFor("s1"));
        assertThat(session.resolve("one.txt")).exists();
        assertThat(session.resolve("two.txt")).exists();
        assertThat(workspaces.close("s1")).contains("loom/session-s1");
        assertThat(git(repo, "show", "loom/session-s1:two.txt")).isEqualTo("2\n");
    }

    @Test
    void conflictingWorkerIsLeftOnItsBranchAndSessionStaysClean() throws Exception {
        workspaces.open("s1");
        runWorker("w1", "a.txt", "worker one\n");
        runWorker("w2", "a.txt", "worker two\n");

        SessionWorkspaces.MergeReport report =
                workspaces.mergeWorkerWork("s1", Set.of("w1", "w2"));

        assertThat(report.merged()).containsExactly("w1");
        assertThat(report.notMerged()).containsOnlyKeys("w2");
        assertThat(report.notMerged().get("w2")).contains("conflict").contains("loom/");
        assertThat(report.describe()).contains("NOT merged: w2");
        Path session = Path.of(workspaces.directoryFor("s1"));
        assertThat(Files.readString(session.resolve("a.txt"))).isEqualTo("worker one\n");
        assertThat(git(session, "status", "--porcelain")).isBlank();
        workspaces.close("s1");
    }

    @Test
    void workerThatDidNotCompleteIsNotMerged() throws Exception {
        workspaces.open("s1");
        runWorker("w1", "half.txt", "partial\n");

        SessionWorkspaces.MergeReport report = workspaces.mergeWorkerWork("s1", Set.of());

        assertThat(report.merged()).isEmpty();
        assertThat(report.notMerged().get("w1")).contains("did not complete");
        assertThat(Path.of(workspaces.directoryFor("s1")).resolve("half.txt")).doesNotExist();
        workspaces.close("s1");
    }

    @Test
    void workerThatCommittedOnABranchOfItsOwnIsStillMerged() throws Exception {
        workspaces.open("s1");
        String dir = workspaces.createNodeWorktree("s1", "w1", "exec-w1");
        git(Path.of(dir), "checkout", "-b", "feature");
        Files.writeString(Path.of(dir).resolve("f.txt"), "committed\n");
        git(Path.of(dir), "add", "-A");
        git(Path.of(dir), "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-m", "work");
        workspaces.removeNodeWorktree("s1", "w1", dir);

        SessionWorkspaces.MergeReport report = workspaces.mergeWorkerWork("s1", Set.of("w1"));

        assertThat(report.merged()).containsExactly("w1");
        assertThat(Path.of(workspaces.directoryFor("s1")).resolve("f.txt")).exists();
        workspaces.close("s1");
    }

    @Test
    void sessionBranchIsKeptWhenAWorkerBranchReferencesItsCommits() throws Exception {
        workspaces.open("s1");
        Files.writeString(Path.of(workspaces.directoryFor("s1")).resolve("plan.txt"), "plan\n");
        runWorker("w1", "one.txt", "1\n"); // the worker's branch now contains the plan commit

        assertThat(workspaces.close("s1")).contains("loom/session-s1");
        assertThat(git(repo, "show", "loom/session-s1:plan.txt")).isEqualTo("plan\n");
    }

    @Test
    void commitsMadeOnADetachedHeadInTheSessionAreKept() throws Exception {
        workspaces.open("s1");
        Path dir = Path.of(workspaces.directoryFor("s1"));
        git(dir, "checkout", "--detach");
        Files.writeString(dir.resolve("stray.txt"), "stray\n");
        git(dir, "add", "-A");
        git(dir, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-m", "stray");

        Optional<String> branch = workspaces.close("s1");

        assertThat(branch).hasValueSatisfying(b -> assertThat(b).startsWith("loom/session-s1-head-"));
        assertThat(git(repo, "show", branch.get() + ":stray.txt")).isEqualTo("stray\n");
    }

    @Test
    void anEarlierAttemptsWorkIsSavedButNotOfferedForMerging() throws Exception {
        workspaces.open("s1");
        String dir = workspaces.createNodeWorktree("s1", "w1", "exec-w1");
        Files.writeString(Path.of(dir).resolve("old.txt"), "old\n");

        workspaces.removeEarlierAttempt(dir);

        assertThat(Files.exists(Path.of(dir))).isFalse();
        assertThat(git(repo, "branch", "--list", "loom/exec-w1-*")).isNotBlank();
        SessionWorkspaces.MergeReport report = workspaces.mergeWorkerWork("s1", Set.of("w1"));
        assertThat(report.merged()).isEmpty();
        assertThat(report.notMerged()).isEmpty();
        workspaces.close("s1");
    }

    @Test
    void nextBatchBuildsOnTheMergedWork() throws Exception {
        workspaces.open("s1");
        runWorker("w1", "one.txt", "1\n");
        workspaces.mergeWorkerWork("s1", Set.of("w1"));

        String worker = workspaces.createNodeWorktree("s1", "w2", "exec-w2");

        assertThat(Path.of(worker).resolve("one.txt")).exists();
        workspaces.removeNodeWorktree("s1", "w2", worker);
        workspaces.close("s1");
    }
}
