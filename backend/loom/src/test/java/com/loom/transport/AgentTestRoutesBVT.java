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

import io.javalin.Javalin;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.engine.agent.AcpAgentBackend;
import com.loom.engine.agent.FakeAcpAgent;
import com.loom.engine.agent.PermissionStore;
import com.loom.transport.routes.AgentTestRoutes;
import org.junit.jupiter.api.*;

@DisplayName("AgentTestRoutes BVT: POST /agent/test over a real ACP subprocess")
class AgentTestRoutesBVT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private int port;
    private Javalin app;

    /** The "agent type" in the request picks which FakeAcpAgent mode the launcher starts. */
    private static AcpAgentBackend launch(String mode, String path) {
        if ("missing".equals(mode)) {
            return new AcpAgentBackend(
                    AgentParameters.builder("/nonexistent/loom-agent").build(),
                    new PermissionStore(),
                    Duration.ofSeconds(5),
                    Duration.ofSeconds(5));
        }
        AgentParameters params =
                AgentParameters.builder("java")
                        .args(
                                "-cp",
                                System.getProperty("java.class.path"),
                                FakeAcpAgent.class.getName(),
                                mode)
                        .build();
        return new AcpAgentBackend(
                params, new PermissionStore(), Duration.ofSeconds(30), Duration.ofSeconds(5));
    }

    @BeforeEach
    void start() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        AgentTestRoutes routes = new AgentTestRoutes(AgentTestRoutesBVT::launch, null, null);
        app = Javalin.create(config -> routes.register(config.routes)).start(port);
    }

    @AfterEach
    void stop() {
        app.stop();
    }

    private JsonNode post(String body) throws Exception {
        HttpResponse<String> resp =
                HTTP.send(
                        HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/agent/test"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        return MAPPER.readTree(resp.body());
    }

    @Test
    @DisplayName("agent answers → ok with version")
    void ok() throws Exception {
        JsonNode json = post("{\"agentType\":\"echo\",\"agentPath\":\"x\"}");
        assertTrue(json.get("ok").asBoolean(), json.toString());
        assertFalse(json.get("version").asText().isBlank());
    }

    @Test
    @DisplayName("agent asks for permission → denied automatically, test still passes")
    void permissionDenied() throws Exception {
        JsonNode json = post("{\"agentType\":\"ask-permission\",\"agentPath\":\"x\"}");
        assertTrue(json.get("ok").asBoolean(), json.toString());
    }

    @Test
    @DisplayName("agent returns no text → ok=false")
    void emptyAnswer() throws Exception {
        JsonNode json = post("{\"agentType\":\"silent\",\"agentPath\":\"x\"}");
        assertFalse(json.get("ok").asBoolean());
        assertTrue(json.get("error").asText().contains("empty"), json.toString());
    }

    @Test
    @DisplayName("agent cannot be launched → ok=false with error")
    void unlaunchable() throws Exception {
        JsonNode json = post("{\"agentType\":\"missing\",\"agentPath\":\"x\"}");
        assertFalse(json.get("ok").asBoolean());
        assertFalse(json.get("error").asText().isBlank());
    }

    @Test
    @DisplayName("no type or path → ok=false")
    void noBinary() throws Exception {
        assertFalse(post("{}").get("ok").asBoolean());
    }
}
