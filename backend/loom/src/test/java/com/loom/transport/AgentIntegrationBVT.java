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
package com.loom.transport;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;

/**
 * Live check of the engine's agent initialization: the engine must have been booted with {@code
 * --agent-type opencode --agent-path opencode --verify-agent}, so that a real opencode talks to a
 * real Ollama model over ACP. CI installs opencode and pulls the model (see the integration job);
 * locally, point {@code OPENCODE_CONFIG} at a config that uses the Ollama provider.
 */
@Tag("integration")
@DisplayName("Agent Integration BVT: opencode + Ollama over ACP, reported on /health")
class AgentIntegrationBVT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    // Worst case: initialize (60 s) + session/new (60 s) + the verification prompt (3 min).
    private static final Duration CONNECT_TIMEOUT = Duration.ofMinutes(6);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private static String baseUrl;
    private static String token;

    @BeforeAll
    static void setup() {
        baseUrl = System.getProperty("loom.integration.baseUrl", "");
        token = System.getProperty("loom.integration.token", "");
        Assumptions.assumeTrue(
                !baseUrl.isBlank(),
                "loom.integration.baseUrl not set — skipping integration tests");
        Assumptions.assumeTrue(
                !token.isBlank(), "loom.integration.token not set — skipping integration tests");
    }

    /** One /health request that is abandoned after {@code timeout}. */
    private static JsonNode agentStatus(Duration timeout) throws Exception {
        HttpResponse<String> resp =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder()
                                        .uri(URI.create(baseUrl + "/health"))
                                        .header("X-Loom-Token", token)
                                        .timeout(timeout)
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        return MAPPER.readTree(resp.body()).path("agent");
    }

    @Test
    @DisplayName("engine connects to opencode and verifies a real model answer")
    void opencodeConnected() throws Exception {
        long deadline = System.nanoTime() + CONNECT_TIMEOUT.toNanos();
        JsonNode agent;
        while (true) {
            // A request in flight never outlives the overall deadline.
            Duration remaining = Duration.ofNanos(Math.max(1, deadline - System.nanoTime()));
            agent =
                    agentStatus(
                            remaining.compareTo(REQUEST_TIMEOUT) < 0 ? remaining : REQUEST_TIMEOUT);
            if (!"connecting".equals(agent.path("state").asText())
                    || System.nanoTime() >= deadline) {
                break;
            }
            Thread.sleep(1000);
        }
        assertEquals("connected", agent.path("state").asText(), agent.toString());
        assertFalse(agent.path("version").asText().isBlank());
    }
}
