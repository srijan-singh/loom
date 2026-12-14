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
 * Live check of {@code POST /agent/test}: a real opencode installation prompting a real Ollama
 * model through the running engine. CI installs opencode and pulls the model (see the integration
 * job); locally, point {@code OPENCODE_CONFIG} at a config that uses the Ollama provider.
 */
@Tag("integration")
@DisplayName("Agent Integration BVT: opencode + Ollama through POST /agent/test")
class AgentIntegrationBVT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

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

    @Test
    @DisplayName("opencode answers a prompt via the local model → ok with version")
    void opencodeRoundTrip() throws Exception {
        HttpResponse<String> resp =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder()
                                        .uri(URI.create(baseUrl + "/agent/test"))
                                        .timeout(Duration.ofSeconds(240))
                                        .header("Content-Type", "application/json")
                                        .header("X-Loom-Token", token)
                                        .POST(
                                                HttpRequest.BodyPublishers.ofString(
                                                        "{\"agentType\":\"opencode\","
                                                                + "\"agentPath\":\"opencode\"}"))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        JsonNode json = MAPPER.readTree(resp.body());
        assertTrue(json.get("ok").asBoolean(), resp.body());
        assertFalse(json.get("version").asText().isBlank());
    }
}
