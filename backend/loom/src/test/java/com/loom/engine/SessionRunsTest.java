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

import org.junit.jupiter.api.Test;

class SessionRunsTest {

    private final SessionRuns runs = new SessionRuns();

    @Test
    void cancelBeforeTheOutcomeIsDecidedInterruptsAndIsSeenBySettle() {
        runs.start("s1");

        assertThat(runs.cancel("s1")).isTrue();
        assertThat(runs.settle("s1")).isTrue();
        runs.end("s1");
    }

    @Test
    void cancelAfterTheOutcomeIsDecidedIsRefused() {
        runs.start("s1");

        assertThat(runs.settle("s1")).isFalse();

        assertThat(runs.cancel("s1")).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        runs.end("s1");
    }

    @Test
    void cancelOfASessionThatIsNotRunningIsRefused() {
        assertThat(runs.cancel("nope")).isFalse();
    }

    @Test
    void cancelAfterTheRunEndedNeverInterruptsThePoolThreadAgain() {
        runs.start("s1");
        runs.end("s1");

        assertThat(runs.cancel("s1")).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void endClearsAnInterruptThatArrivedLate() {
        runs.start("s1");
        runs.cancel("s1");

        runs.end("s1");

        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }
}
