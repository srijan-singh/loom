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
package com.loom.storage;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import com.loom.domain.AgentDefinition;
import com.loom.storage.repository.AgentRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Writes made inside a transaction all take effect, or none does. */
class InTransactionTest {

    private Path dbFile;
    private AgentRepository agents;

    @BeforeEach
    void setUp() throws Exception {
        dbFile = Files.createTempFile("loom-tx-", ".db");
        agents = new AgentRepository(new DatabaseManager(dbFile.toString()));
    }

    @AfterEach
    void tearDown() throws Exception {
        Files.deleteIfExists(dbFile);
    }

    private static AgentDefinition agent() {
        AgentDefinition a = new AgentDefinition();
        a.setName("a");
        return a;
    }

    @Test
    void commitsWhenWorkSucceeds() {
        AgentDefinition a = agent();
        agents.inTransaction(() -> agents.save(a));

        assertTrue(agents.findById(a.getId()).isPresent());
    }

    @Test
    void rollsBackWhenWorkFails() {
        AgentDefinition a = agent();
        assertThrows(
                IllegalStateException.class,
                () ->
                        agents.inTransaction(
                                () -> {
                                    agents.save(a);
                                    throw new IllegalStateException("boom");
                                }));

        assertTrue(agents.findById(a.getId()).isEmpty());
    }

    @Test
    void deleteInsideFailedTransactionKeepsExistingAgent() {
        AgentDefinition existing = agent();
        agents.save(existing);

        assertThrows(
                IllegalStateException.class,
                () ->
                        agents.inTransaction(
                                () -> {
                                    agents.delete(existing.getId());
                                    throw new IllegalStateException("boom");
                                }));

        assertTrue(agents.findById(existing.getId()).isPresent());
    }
}
