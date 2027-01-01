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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ApprovalLevelTest {

    @Test
    void eachLevelCoversItselfAndBelowOnly() {
        assertTrue(ApprovalLevel.WRITE.covers(ApprovalLevel.READ));
        assertTrue(ApprovalLevel.WRITE.covers(ApprovalLevel.WRITE));
        assertFalse(ApprovalLevel.WRITE.covers(ApprovalLevel.COMMANDS));
        assertFalse(ApprovalLevel.READ.covers(ApprovalLevel.WRITE));
    }

    @Test
    void askAndUnknownKindsAreNeverCovered() {
        assertFalse(ApprovalLevel.COMMANDS.covers(null));
        assertFalse(ApprovalLevel.COMMANDS.covers(ApprovalLevel.ASK));
        assertFalse(ApprovalLevel.ASK.covers(ApprovalLevel.READ));
    }

    @Test
    void parseFallsBackToAsk() {
        assertEquals(ApprovalLevel.WRITE, ApprovalLevel.parse("write"));
        assertEquals(ApprovalLevel.ASK, ApprovalLevel.parse("everything"));
        assertEquals(ApprovalLevel.ASK, ApprovalLevel.parse(null));
        assertEquals(ApprovalLevel.ASK, ApprovalLevel.parse(3));
    }
}
