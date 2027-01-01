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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A {@link SessionGit} whose branches are named by the test. */
public class FakeSessionGit implements SessionGit {

    /** Branches per session id, as {@code session id + ":" + branch}. */
    private final List<String> owned = new ArrayList<>();

    private final Set<String> unmerged = new HashSet<>();
    public final List<String> removed = new ArrayList<>();
    public volatile Runnable onBranches;

    /** Gives a session a branch; {@code isUnmerged} says whether it holds unmerged work. */
    public void branch(String sessionId, String branch, boolean isUnmerged) {
        owned.add(sessionId + ":" + branch);
        if (isUnmerged) {
            unmerged.add(branch);
        }
    }

    @Override
    public List<String> branches(String sessionId, List<String> executionIds) {
        Runnable hook = onBranches;
        if (hook != null) {
            hook.run();
        }
        return owned.stream()
                .filter(o -> o.startsWith(sessionId + ":"))
                .map(o -> o.substring(sessionId.length() + 1))
                .toList();
    }

    @Override
    public List<String> unmerged(List<String> branches) {
        return branches.stream().filter(unmerged::contains).toList();
    }

    @Override
    public List<String> remove(String sessionId, List<String> executionIds, List<String> branches) {
        removed.addAll(branches);
        return List.of();
    }
}
