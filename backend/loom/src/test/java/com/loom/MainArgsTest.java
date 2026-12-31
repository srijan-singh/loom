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
package com.loom;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Main: agent option parsing")
class MainArgsTest {

    @Test
    @DisplayName("returns the value after the flag")
    void value() {
        assertEquals(
                "/bin/oc",
                Main.argValue(
                        new String[] {"--agent-path", "/bin/oc", "--verify-agent"},
                        "--agent-path"));
    }

    @Test
    @DisplayName("an absent flag is null, so the PATH fallback still applies")
    void absent() {
        assertNull(Main.argValue(new String[] {"--agent-type", "opencode"}, "--agent-path"));
        assertNull(Main.argValue(new String[] {}, "--agent-path"));
    }

    @Test
    @DisplayName("a flag with no value is a configuration error")
    void missingValue() {
        assertThrows(
                IllegalArgumentException.class,
                () -> Main.argValue(new String[] {"--agent-path"}, "--agent-path"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        Main.argValue(
                                new String[] {"--agent-path", "--verify-agent"}, "--agent-path"));
    }

    @Test
    @DisplayName("V1 drives OpenCode only: a path alone means OpenCode, other types are refused")
    void openCodeOnly() {
        assertEquals("opencode", Main.requireOpenCode(null));
        assertEquals("opencode", Main.requireOpenCode("opencode"));
        for (String type : new String[] {"claude", "codex", "other", ""}) {
            assertThrows(IllegalArgumentException.class, () -> Main.requireOpenCode(type));
        }
    }
}
