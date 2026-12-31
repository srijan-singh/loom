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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs {@link OpencodeCapabilityClient} against a real OpenCode 2.x binary. This is where an
 * OpenCode release that changes {@code GET /api/mcp} shows up first (D-016).
 *
 * <p>Set {@code LOOM_INTEGRATION_OPENCODE} to the executable. The binary uses its normal
 * configuration and data directories, so point {@code XDG_DATA_HOME}, {@code XDG_CONFIG_HOME},
 * {@code XDG_STATE_HOME} and {@code XDG_CACHE_HOME} at a scratch directory when running it, so a
 * first 2.x start cannot touch a 1.x install.
 */
@Tag("integration")
@DisplayName("OpencodeCapabilityClient against a real OpenCode 2.x")
class OpencodeCapabilityClientIntegrationBVT {

    @TempDir Path project;

    @Test
    void listsConfiguredMcpServersWithStatus() throws Exception {
        String binary = System.getenv("LOOM_INTEGRATION_OPENCODE");
        Assumptions.assumeTrue(
                binary != null && !binary.isBlank(), "LOOM_INTEGRATION_OPENCODE is not set");
        Files.writeString(
                project.resolve("opencode.json"),
                "{\"mcp\":{\"servers\":{"
                        + "\"loom-off\":{\"type\":\"local\",\"command\":[\"/usr/bin/false\"],"
                        + "\"disabled\":true},"
                        + "\"loom-broken\":{\"type\":\"local\",\"command\":[\"/usr/bin/false\"]}"
                        + "}}}");

        try (OpencodeCapabilityClient client = new OpencodeCapabilityClient(binary)) {
            List<AgentCapabilities.McpServer> servers =
                    client.mcpServers(project.toRealPath()).orElseThrow();

            assertTrue(
                    servers.contains(new AgentCapabilities.McpServer("loom-off", "disabled")),
                    servers.toString());
            assertEquals(
                    "failed",
                    servers.stream()
                            .filter(s -> s.name().equals("loom-broken"))
                            .findFirst()
                            .orElseThrow()
                            .status());
        }
    }
}
