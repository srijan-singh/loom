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
import java.util.List;

import com.loom.domain.AgentExecution;
import com.loom.domain.Session;
import com.loom.storage.repository.AgentExecutionRepository;

/**
 * Finds what deleting sessions leaves in git, so a delete can be all or nothing. Every route that
 * deletes sessions (one session, retention, a workflow, a workspace) takes a {@link Plan} first.
 */
public class SessionCleanup {

    private final AgentExecutionRepository executionRepository;
    private SessionGit git;

    public SessionCleanup(AgentExecutionRepository executionRepository) {
        this.executionRepository = executionRepository;
    }

    /** Sets the repository to look in. Without it sessions are taken to have no git footprint. */
    public void withGit(SessionGit sessionGit) {
        this.git = sessionGit;
    }

    /**
     * Looks up the git footprint of {@code sessions}. Call it before their rows are deleted, since
     * the executions that name the preserved branches go with them.
     */
    public Plan plan(List<Session> sessions) {
        return new Plan(sessions);
    }

    /** The git side of deleting some sessions. */
    public final class Plan {

        private record Item(String sessionId, List<String> executionIds, List<String> branches) {}

        private final List<Item> items = new ArrayList<>();
        private final List<String> unmerged = new ArrayList<>();

        private Plan(List<Session> sessions) {
            if (git == null) {
                return;
            }
            for (Session s : sessions) {
                List<String> executionIds =
                        executionRepository.findBySessionId(s.getId()).stream()
                                .map(AgentExecution::getId)
                                .toList();
                List<String> branches = git.branches(s.getId(), executionIds);
                items.add(new Item(s.getId(), executionIds, branches));
                unmerged.addAll(git.unmerged(branches));
            }
        }

        /** The branches holding work that git does not consider merged. Deleting loses them. */
        public List<String> unmerged() {
            return unmerged;
        }

        /**
         * Removes the worktrees and branches; call it once the rows are deleted.
         *
         * @return what could not be removed
         */
        public List<String> remove() {
            List<String> left = new ArrayList<>();
            for (Item i : items) {
                left.addAll(git.remove(i.sessionId(), i.executionIds(), i.branches()));
            }
            return left;
        }
    }
}
