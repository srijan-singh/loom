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
package com.loom.storage.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import com.loom.domain.SessionMessage;
import com.loom.storage.DatabaseManager;

/** The supervisor log. Rows go with their session (ON DELETE CASCADE). */
public class SessionMessageRepository extends BaseRepository<SessionMessage> {

    private static final String TABLE = "session_messages";

    private static final String SAVE =
            upsert(
                    TABLE,
                    COL_ID,
                    "session_id",
                    "created_at",
                    "sender",
                    "recipient",
                    "kind",
                    "text");

    public SessionMessageRepository(DatabaseManager db) {
        super(db, TABLE);
        setMapper(this::map);
    }

    public void save(SessionMessage m) {
        db().update(
                        SAVE,
                        ps -> {
                            ps.setString(1, m.getId());
                            ps.setString(2, m.getSessionId());
                            ps.setLong(3, m.getCreatedAt());
                            ps.setString(4, m.getSender());
                            ps.setString(5, m.getRecipient());
                            ps.setString(6, m.getKind());
                            ps.setString(7, m.getText());
                        });
    }

    /** The session's log, oldest first. */
    public List<SessionMessage> findBySessionId(String sessionId) {
        return db().queryList(
                        "SELECT * FROM "
                                + TABLE
                                + " WHERE session_id = ? ORDER BY created_at, rowid",
                        ps -> ps.setString(1, sessionId),
                        this::map);
    }

    private SessionMessage map(ResultSet rs) throws SQLException {
        SessionMessage m = new SessionMessage();
        m.setId(rs.getString(COL_ID));
        m.setSessionId(rs.getString("session_id"));
        m.setCreatedAt(rs.getLong("created_at"));
        m.setSender(rs.getString("sender"));
        m.setRecipient(rs.getString("recipient"));
        m.setKind(rs.getString("kind"));
        m.setText(rs.getString("text"));
        return m;
    }
}
