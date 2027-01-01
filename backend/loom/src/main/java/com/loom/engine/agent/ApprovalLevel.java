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
package com.loom.engine.agent;

import java.util.Locale;

/**
 * How much blast radius an agent's permission request may have before a person must answer it. Each
 * level also approves everything below it. Requests the level does not cover wait for the operator.
 */
public enum ApprovalLevel {
    /** Every request waits for the operator. */
    ASK,
    /** Reading, searching and thinking. */
    READ,
    /** Also creating, editing, moving and deleting files (inside the session's worktree). */
    WRITE,
    /** Also running commands and fetching from the network. */
    COMMANDS;

    /** {@code true} if a request needing {@code needed} may be approved without asking. */
    public boolean covers(ApprovalLevel needed) {
        return needed != null && needed != ASK && needed.compareTo(this) <= 0;
    }

    /**
     * The level named by a workflow's {@code autoApprove} setting; {@link #ASK} if unset or bad.
     */
    public static ApprovalLevel parse(Object value) {
        if (value instanceof String text) {
            try {
                return valueOf(text.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return ASK;
            }
        }
        return ASK;
    }
}
