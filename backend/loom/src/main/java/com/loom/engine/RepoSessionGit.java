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

import java.util.List;

import com.loom.engine.WorktreeManager.WorktreeException;

/** {@link SessionGit} for the repository the engine's agents work in. */
public class RepoSessionGit implements SessionGit {

    private final WorktreeManager worktrees;
    private final String repoRoot;

    public RepoSessionGit(WorktreeManager worktrees, String repoRoot) {
        this.worktrees = worktrees;
        this.repoRoot = repoRoot;
    }

    /** A git failure is thrown, so a delete is refused rather than done blind. */
    @Override
    public List<String> branches(String sessionId, List<String> executionIds) {
        try {
            worktrees.preserveSession(sessionId, executionIds);
            return worktrees.sessionBranches(repoRoot, sessionId, executionIds);
        } catch (WorktreeException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    @Override
    public List<String> unmerged(List<String> branches) {
        try {
            return worktrees.unmergedBranches(repoRoot, branches);
        } catch (WorktreeException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    @Override
    public List<String> remove(String sessionId, List<String> executionIds, List<String> branches) {
        return worktrees.removeSession(repoRoot, sessionId, executionIds, branches);
    }
}
