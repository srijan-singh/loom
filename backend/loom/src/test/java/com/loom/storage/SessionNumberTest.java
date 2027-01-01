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

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import com.loom.domain.Session;
import com.loom.domain.SessionStatus;
import com.loom.domain.Workspace;
import com.loom.storage.repository.SessionRepository;
import com.loom.storage.repository.WorkspaceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A session's number counts up per workspace and survives deleting older sessions. */
class SessionNumberTest {

    private Path dbFile;

    @BeforeEach
    void setUp() throws Exception {
        dbFile = Files.createTempFile("loom-number-", ".db");
    }

    @AfterEach
    void tearDown() throws Exception {
        Files.deleteIfExists(dbFile);
    }

    private static String workspace(DatabaseManager db) {
        Workspace w = new Workspace();
        w.setName("w");
        new WorkspaceRepository(db).save(w);
        return w.getId();
    }

    private static Session session(String workspaceId) {
        Session s = new Session();
        s.setWorkspaceId(workspaceId);
        s.setStatus(SessionStatus.COMPLETED);
        s.setStartedAt(System.currentTimeMillis());
        return s;
    }

    @Test
    void numbersCountPerWorkspaceAndAreNotReusedWhileNewerSessionsExist() {
        DatabaseManager db = new DatabaseManager(dbFile.toString());
        SessionRepository sessions = new SessionRepository(db);
        String a = workspace(db);
        String b = workspace(db);
        Session a1 = session(a);
        Session a2 = session(a);
        Session b1 = session(b);
        sessions.saveNew(a1);
        sessions.saveNew(a2);
        sessions.saveNew(b1);
        assertEquals(1, a1.getNumber());
        assertEquals(2, a2.getNumber());
        assertEquals(1, b1.getNumber());

        sessions.delete(a1.getId()); // pruned: the rest keep their numbers
        Session a3 = session(a);
        sessions.saveNew(a3);

        assertEquals(2, sessions.findById(a2.getId()).orElseThrow().getNumber());
        assertEquals(3, sessions.findById(a3.getId()).orElseThrow().getNumber());
    }

    @Test
    void databaseCreatedBeforeNumbersGetsThemInStartOrder() throws Exception {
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
                    "INSERT INTO sessions (id, workspace_id, status, started_at) VALUES"
                            + " ('late', 'a', 'COMPLETED', 20), ('early', 'a', 'COMPLETED', 10),"
                            + " ('other', 'b', 'COMPLETED', 30)");
        }

        SessionRepository sessions = new SessionRepository(new DatabaseManager(dbFile.toString()));

        assertEquals(1, sessions.findById("early").orElseThrow().getNumber());
        assertEquals(2, sessions.findById("late").orElseThrow().getNumber());
        assertEquals(1, sessions.findById("other").orElseThrow().getNumber());
    }
}
