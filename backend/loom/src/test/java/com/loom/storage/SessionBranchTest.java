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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import com.loom.domain.Session;
import com.loom.domain.SessionStatus;
import com.loom.storage.repository.SessionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The branch holding a session's work is stored with the session. */
class SessionBranchTest {

    private Path dbFile;

    @BeforeEach
    void setUp() throws Exception {
        dbFile = Files.createTempFile("loom-branch-", ".db");
    }

    @AfterEach
    void tearDown() throws Exception {
        Files.deleteIfExists(dbFile);
    }

    private static Session session(String branch) {
        Session s = new Session();
        s.setStatus(SessionStatus.COMPLETED);
        s.setStartedAt(1L);
        s.setBranch(branch);
        return s;
    }

    @Test
    void branchIsSavedAndLoaded() {
        SessionRepository sessions = new SessionRepository(new DatabaseManager(dbFile.toString()));
        Session withBranch = session("loom/session-x");
        Session without = session(null);
        sessions.save(withBranch);
        sessions.save(without);

        assertEquals(
                "loom/session-x", sessions.findById(withBranch.getId()).orElseThrow().getBranch());
        assertNull(sessions.findById(without.getId()).orElseThrow().getBranch());
    }

    @Test
    void databaseCreatedBeforeTheBranchColumnIsUpgraded() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
                Statement st = conn.createStatement()) {
            st.executeUpdate(
                    "CREATE TABLE sessions (id TEXT PRIMARY KEY, workspace_id TEXT,"
                            + " workflow_definition_id TEXT, status TEXT, started_at INTEGER,"
                            + " completed_at INTEGER)");
            st.executeUpdate(
                    "CREATE TABLE workspace_knowledge (id TEXT PRIMARY KEY, workspace_id TEXT,"
                            + " source_execution_id TEXT, title TEXT, content TEXT, tags TEXT,"
                            + " created_at INTEGER)");
            st.executeUpdate(
                    "CREATE TABLE agent_definitions (id TEXT PRIMARY KEY, name TEXT NOT NULL,"
                            + " role_description TEXT, created_at INTEGER NOT NULL,"
                            + " updated_at INTEGER NOT NULL)");
            st.executeUpdate(
                    "INSERT INTO sessions (id, status, started_at) VALUES ('old', 'COMPLETED', 1)");
        }

        SessionRepository sessions = new SessionRepository(new DatabaseManager(dbFile.toString()));

        assertNull(sessions.findById("old").orElseThrow().getBranch());
        Session s = sessions.findById("old").orElseThrow();
        s.setBranch("loom/session-old");
        sessions.save(s);
        assertEquals("loom/session-old", sessions.findById("old").orElseThrow().getBranch());
    }
}
