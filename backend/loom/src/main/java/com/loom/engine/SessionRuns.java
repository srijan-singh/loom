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

import java.util.HashMap;
import java.util.Map;

/**
 * The thread running each session, so a session can be cancelled. Every operation holds one lock,
 * which makes cancellation atomic with the two moments that matter:
 *
 * <ul>
 *   <li>the executor deciding the session's outcome ({@link #settle}): a cancel accepted before it
 *       is reflected in the outcome, a cancel after it is refused;
 *   <li>the run ending ({@link #end}): the pool thread may then start another session, so it must
 *       not be interrupted on behalf of this one.
 * </ul>
 */
public class SessionRuns {

    private static final class Run {
        private final Thread thread;
        private boolean settled;

        Run(Thread thread) {
            this.thread = thread;
        }
    }

    private final Map<String, Run> runs = new HashMap<>();

    /** Registers the calling thread as the one running the session. */
    public synchronized void start(String sessionId) {
        runs.put(sessionId, new Run(Thread.currentThread()));
    }

    /**
     * Interrupts the thread running the session.
     *
     * @return {@code false} when the session is not running or its outcome is already decided
     */
    public synchronized boolean cancel(String sessionId) {
        Run run = runs.get(sessionId);
        if (run == null || run.settled) {
            return false;
        }
        run.thread.interrupt();
        return true;
    }

    /**
     * Called by the executor, on the session's thread, when it decides the outcome: from here on
     * {@link #cancel} is refused. Clears the thread's interrupt flag so the final writes are not
     * themselves interrupted.
     *
     * @return whether the session was cancelled
     */
    public synchronized boolean settle(String sessionId) {
        Run run = runs.get(sessionId);
        if (run != null && run.thread == Thread.currentThread()) {
            run.settled = true;
        }
        return Thread.interrupted();
    }

    /** Called when the session's run is over; the thread leaves with a clean interrupt flag. */
    public synchronized void end(String sessionId) {
        runs.remove(sessionId);
        Thread.interrupted();
    }
}
