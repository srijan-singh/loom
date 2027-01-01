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
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorktreeManagerTest {

    private static void git(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = dir.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertThat(process.waitFor()).isZero();
    }

    @Test
    void cleanupFindsTheSourceRepositoryWhenItsPathEndsInASpace(@TempDir Path tmp)
            throws Exception {
        Path repo = Files.createDirectory(tmp.resolve("repo "));
        git(repo, "init");
        git(
                repo,
                "-c",
                "user.name=t",
                "-c",
                "user.email=t@t",
                "commit",
                "--allow-empty",
                "-m",
                "init");
        WorktreeManager manager = new WorktreeManager(tmp.resolve("wt").toString());
        String worktree = manager.create("n1", "e1", repo.toString());

        assertThat(manager.cleanup(worktree)).isTrue();
        assertThat(Files.exists(Path.of(worktree))).isFalse();
    }

    @Test
    void removeSessionLeavesNothingOfTheSessionAndNothingOfOthers(@TempDir Path tmp)
            throws Exception {
        Path repo = Files.createDirectory(tmp.resolve("repo"));
        git(repo, "init");
        String[] id = {"-c", "user.name=t", "-c", "user.email=t@t"};
        git(repo, id[0], id[1], id[2], id[3], "commit", "--allow-empty", "-m", "init");
        git(repo, "branch", "loom/session-s1"); // same commit as HEAD, so merged
        git(repo, "branch", "loom/session-s1-head-5");
        git(repo, "branch", "loom/session-s10"); // another session whose id starts with s1
        git(repo, "branch", "loom/e1-n1-1-99"); // preserved by execution e1
        git(repo, "branch", "feature");
        git(repo, "checkout", "-q", "-b", "loom/session-s1-work");
        git(repo, id[0], id[1], id[2], id[3], "commit", "--allow-empty", "-m", "work");
        git(repo, "checkout", "-q", "-"); // back to the initial branch; the work branch is ahead
        git(repo, "branch", "-m", "loom/session-s1-work", "loom/e1-n2-1-100");
        WorktreeManager manager = new WorktreeManager(tmp.resolve("wt").toString());
        String path = repo.toString();
        String worktree = manager.create("n1", "e1", path);

        List<String> branches = manager.sessionBranches(path, "s1", List.of("e1"));
        assertThat(branches)
                .containsExactlyInAnyOrder(
                        "loom/session-s1",
                        "loom/session-s1-head-5",
                        "loom/e1-n1-1-99",
                        "loom/e1-n2-1-100");
        assertThat(manager.unmergedBranches(path, branches)).containsExactly("loom/e1-n2-1-100");

        assertThat(manager.removeSession(path, "s1", List.of("e1"), branches)).isEmpty();

        assertThat(Files.exists(Path.of(worktree))).isFalse();
        assertThat(manager.sessionBranches(path, "s1", List.of("e1"))).isEmpty();
        assertThat(manager.sessionBranches(path, "s10", List.of()))
                .containsExactly("loom/session-s10");
    }

    @Test
    void removeSessionKeepsDirtyWorktreeAndRepoSessionGitPreservesItFirst(@TempDir Path tmp)
            throws Exception {
        Path repo = Files.createDirectory(tmp.resolve("repo"));
        git(repo, "init");
        git(
                repo,
                "-c",
                "user.name=t",
                "-c",
                "user.email=t@t",
                "commit",
                "--allow-empty",
                "-m",
                "init");
        WorktreeManager manager = new WorktreeManager(tmp.resolve("wt").toString());
        String worktree = manager.create("n1", "e1", repo.toString());
        Files.writeString(Path.of(worktree).resolve("unsaved.txt"), "important");

        // Direct removal without preservation must not force-remove unsaved work.
        List<String> left = manager.removeSession(repo.toString(), "s1", List.of("e1"), List.of());
        assertThat(left).containsExactly(worktree);
        assertThat(Files.exists(Path.of(worktree))).isTrue();

        // Pre-delete flow via RepoSessionGit preserves the work and reports the unmerged branch.
        RepoSessionGit sessionGit = new RepoSessionGit(manager, repo.toString());
        List<String> branches = sessionGit.branches("s1", List.of("e1"));
        assertThat(branches).hasSize(1);
        assertThat(sessionGit.unmerged(branches)).containsExactlyElementsOf(branches);
    }
}
