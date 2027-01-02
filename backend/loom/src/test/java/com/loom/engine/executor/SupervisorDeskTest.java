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
package com.loom.engine.executor;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import com.loom.engine.graph.SupervisorCharter;
import com.loom.engine.graph.SupervisorResponse;
import com.loom.transport.SSEManager;
import org.junit.jupiter.api.Test;

class SupervisorDeskTest {

    private final SupervisorDesk desk = new SupervisorDesk(null, new SSEManager());

    @Test
    void notesAreOnlyTakenWhileASupervisorRunsAndAreHandedOverOnce() {
        assertThat(desk.note("s", "hi")).isEmpty();

        desk.begin("s");
        desk.note("s", "one");
        desk.note("s", "two");

        assertThat(desk.takeNotes("s")).containsExactly("one", "two");
        assertThat(desk.takeNotes("s")).isEmpty();
    }

    @Test
    void aHeldDecisionIsApprovedOrReplacedByTheUser() throws Exception {
        SupervisorResponse proposed = new SupervisorResponse();
        proposed.setDispatchTo(List.of("w1"));
        assertThat(desk.decide("s", null)).isFalse();

        CompletableFuture<Optional<SupervisorResponse>> approved =
                CompletableFuture.supplyAsync(() -> review(proposed));
        decideWhenHeld(null);
        assertThat(approved.get()).isEmpty();

        SupervisorResponse replacement = new SupervisorResponse();
        replacement.setDone(true);
        CompletableFuture<Optional<SupervisorResponse>> overridden =
                CompletableFuture.supplyAsync(() -> review(proposed));
        decideWhenHeld(replacement);
        assertThat(overridden.get()).containsSame(replacement);
    }

    @Test
    void charterComesFromWorkflowMetadata() {
        SupervisorCharter c =
                SupervisorCharter.from(
                        Map.of(
                                "supervisor",
                                Map.of(
                                        "scope", " the API ",
                                        "privileges", "read",
                                        "verifyWorkers", true)));

        assertThat(c.scope()).isEqualTo("the API");
        assertThat(c.guardrails()).isNull();
        assertThat(c.privileges()).isNotNull();
        assertThat(c.verifyWorkers()).isTrue();
        assertThat(c.reviewDecisions()).isFalse();
        assertThat(SupervisorCharter.from(null)).isSameAs(SupervisorCharter.NONE);
    }

    private Optional<SupervisorResponse> review(SupervisorResponse proposed) {
        try {
            return desk.review("s", "sup", proposed);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Answers the decision as soon as the review holds it. */
    private void decideWhenHeld(SupervisorResponse replacement) throws InterruptedException {
        for (int i = 0; i < 300 && !desk.decide("s", replacement); i++) {
            Thread.sleep(10);
        }
    }
}
