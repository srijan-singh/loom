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
import java.sql.Types;
import java.util.List;
import java.util.Map;

import com.loom.domain.Session;
import com.loom.domain.SessionStatus;
import com.loom.storage.DatabaseManager;

public class SessionRepository extends BaseRepository<Session> {

    // column names
    private static final String COL_WORKSPACE_ID = "workspace_id";
    private static final String COL_WORKFLOW_DEFINITION_ID = "workflow_definition_id";
    private static final String COL_STATUS = "status";
    private static final String COL_STARTED_AT = "started_at";
    private static final String COL_COMPLETED_AT = "completed_at";
    private static final String COL_BRANCH = "branch";
    private static final String COL_NAME = "name";
    private static final String COL_NUMBER = "number";

    // queries
    private static final String TABLE = "sessions";

    private static final String FIND_BY_WORKSPACE_ID =
            "SELECT * FROM sessions WHERE workspace_id = ?";

    private static final String FIND_BY_STATUS = "SELECT * FROM sessions WHERE status = ?";

    private static final String NEXT_NUMBER =
            "SELECT COALESCE(MAX(number), 0) + 1 FROM sessions WHERE workspace_id = ?";

    private static final String COUNT_KNOWLEDGE =
            "SELECT COUNT(*) FROM workspace_knowledge wk"
                    + " JOIN agent_executions ae ON ae.id = wk.source_execution_id"
                    + " WHERE ae.session_id = ?";

    private static final String RENAME = "UPDATE sessions SET name = ? WHERE id = ?";

    private static final String SAVE =
            upsert(
                    TABLE,
                    Map.of(COL_WORKFLOW_DEFINITION_ID, "workflow_definitions"),
                    COL_ID,
                    COL_WORKSPACE_ID,
                    COL_WORKFLOW_DEFINITION_ID,
                    COL_STATUS,
                    COL_STARTED_AT,
                    COL_COMPLETED_AT,
                    COL_BRANCH,
                    COL_NUMBER);

    public SessionRepository(DatabaseManager db) {
        super(db, TABLE);
        setMapper(this::map);
    }

    /**
     * Deletes the session and its executions. Knowledge written by those executions is workspace
     * knowledge and stays; it keeps the session's name as {@code source_session_label} instead of
     * its link to the execution.
     */
    @Override
    public void delete(String id) {
        deleteAfter(
                id,
                "UPDATE workspace_knowledge SET source_session_label ="
                        + " (SELECT COALESCE(s.name, 'Session #' || s.number, 'a removed session')"
                        + " FROM sessions s JOIN agent_executions ae ON ae.session_id = s.id"
                        + " WHERE ae.id = workspace_knowledge.source_execution_id),"
                        + " source_execution_id = NULL"
                        + " WHERE source_execution_id IN"
                        + " (SELECT id FROM agent_executions WHERE session_id = ?)",
                "DELETE FROM agent_executions WHERE session_id = ?");
    }

    /** How many knowledge entries the session's executions wrote. */
    public int countKnowledge(String sessionId) {
        return db().queryOne(COUNT_KNOWLEDGE, ps -> ps.setString(1, sessionId), rs -> rs.getInt(1))
                .orElse(0);
    }

    public void save(Session session) {
        db().update(
                        SAVE,
                        ps -> {
                            ps.setString(1, session.getId());
                            ps.setString(2, session.getWorkspaceId());
                            ps.setString(3, session.getWorkflowDefinitionId());
                            ps.setString(
                                    4,
                                    session.getStatus() != null
                                            ? session.getStatus().name()
                                            : null);
                            ps.setLong(5, session.getStartedAt());
                            if (session.getCompletedAt() != null)
                                ps.setLong(6, session.getCompletedAt());
                            else ps.setNull(6, Types.BIGINT);
                            ps.setString(7, session.getBranch());
                            if (session.getNumber() != null) ps.setInt(8, session.getNumber());
                            else ps.setNull(8, Types.INTEGER);
                        });
    }

    /**
     * Saves a new session with the next number of its workspace (1, 2, 3 ...). The number is fixed
     * for the session's life, so deleting or pruning older sessions never renumbers the rest.
     */
    public synchronized void saveNew(Session session) {
        session.setNumber(
                db().queryOne(
                                NEXT_NUMBER,
                                ps -> ps.setString(1, session.getWorkspaceId()),
                                rs -> rs.getInt(1))
                        .orElse(1));
        save(session);
    }

    /**
     * Sets the user's name for the session; {@code null} clears it. Kept out of {@link #save} so
     * the engine, which saves whole sessions it loaded earlier, cannot undo a rename.
     */
    public void rename(String id, String name) {
        db().update(
                        RENAME,
                        ps -> {
                            ps.setString(1, name);
                            ps.setString(2, id);
                        });
    }

    public List<Session> findByWorkspaceId(String workspaceId) {
        return db().queryList(FIND_BY_WORKSPACE_ID, ps -> ps.setString(1, workspaceId), this::map);
    }

    public List<Session> findByWorkflowId(String workflowDefinitionId) {
        return db().queryList(
                        "SELECT * FROM sessions WHERE workflow_definition_id = ?",
                        ps -> ps.setString(1, workflowDefinitionId),
                        this::map);
    }

    public List<Session> findByStatus(SessionStatus status) {
        return db().queryList(FIND_BY_STATUS, ps -> ps.setString(1, status.name()), this::map);
    }

    private Session map(ResultSet rs) throws SQLException {
        Session s = new Session();
        s.setId(rs.getString(COL_ID));
        s.setWorkspaceId(rs.getString(COL_WORKSPACE_ID));
        s.setWorkflowDefinitionId(rs.getString(COL_WORKFLOW_DEFINITION_ID));
        String status = rs.getString(COL_STATUS);
        if (status != null) s.setStatus(SessionStatus.valueOf(status));
        s.setStartedAt(rs.getLong(COL_STARTED_AT));
        s.setCompletedAt(getLongOrNull(rs, COL_COMPLETED_AT));
        s.setBranch(rs.getString(COL_BRANCH));
        s.setName(rs.getString(COL_NAME));
        int number = rs.getInt(COL_NUMBER);
        s.setNumber(rs.wasNull() ? null : number);
        return s;
    }
}
