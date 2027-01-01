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

import com.loom.domain.Workspace;
import com.loom.storage.DatabaseManager;

public class WorkspaceRepository extends BaseRepository<Workspace> {

    // column names
    private static final String COL_NAME = "name";
    private static final String COL_DESCRIPTION = "description";
    private static final String COL_CREATED_AT = "created_at";

    // queries
    private static final String TABLE = "workspaces";

    private static final String FIND_BY_WORKFLOW =
            String.join(
                    " ",
                    "SELECT w.* FROM workspaces w",
                    " JOIN workspace_workflows ww ON w.id = ww.workspace_id",
                    " WHERE ww.workflow_definition_id = ?");

    private static final String SAVE =
            upsert(TABLE, COL_ID, COL_NAME, COL_DESCRIPTION, COL_CREATED_AT);

    private static final String UPDATE =
            "UPDATE workspaces SET name = ?, description = ? WHERE id = ?";

    public WorkspaceRepository(DatabaseManager db) {
        super(db, TABLE);
        setMapper(this::map);
    }

    public void save(Workspace workspace) {
        db().update(
                        SAVE,
                        ps -> {
                            ps.setString(1, workspace.getId());
                            ps.setString(2, workspace.getName());
                            ps.setString(3, workspace.getDescription());
                            ps.setLong(4, workspace.getCreatedAt());
                        });
    }

    /** Updates name and description of an existing workspace. Returns true if updated. */
    public boolean update(Workspace workspace) {
        int rows =
                db().update(
                                UPDATE,
                                ps -> {
                                    ps.setString(1, workspace.getName());
                                    ps.setString(2, workspace.getDescription());
                                    ps.setString(3, workspace.getId());
                                });
        return rows > 0;
    }

    /**
     * Deletes the workspace with its knowledge, sessions, executions and workflows. A workflow
     * belongs to one workspace (D-017), so its workflows go with it.
     */
    @Override
    public void delete(String id) {
        inTransaction(
                () -> {
                    List<String> workflowIds =
                            db().queryList(
                                            "SELECT workflow_definition_id FROM workspace_workflows"
                                                    + " WHERE workspace_id = ?",
                                            ps -> ps.setString(1, id),
                                            rs -> rs.getString(1));
                    deleteAfter(
                            id,
                            "DELETE FROM workspace_knowledge WHERE workspace_id = ?",
                            "DELETE FROM agent_executions WHERE session_id IN"
                                    + " (SELECT id FROM sessions WHERE workspace_id = ?)",
                            "DELETE FROM sessions WHERE workspace_id = ?",
                            "DELETE FROM workspace_workflows WHERE workspace_id = ?");
                    for (String workflowId : workflowIds) {
                        db().update(
                                        "DELETE FROM workflow_definitions WHERE id = ?"
                                                + " AND NOT EXISTS (SELECT 1 FROM workspace_workflows"
                                                + " WHERE workflow_definition_id = ?)",
                                        ps -> {
                                            ps.setString(1, workflowId);
                                            ps.setString(2, workflowId);
                                        });
                    }
                });
    }

    /** Number of workflows linked to the workspace via the join table. */
    public int countWorkflows(String workspaceId) {
        return db().queryOne(
                        "SELECT COUNT(*) FROM workspace_workflows WHERE workspace_id = ?",
                        ps -> ps.setString(1, workspaceId),
                        rs -> rs.getInt(1))
                .orElse(0);
    }

    /** Returns all workspaces linked to the given workflow via the join table. */
    public List<Workspace> findByWorkflowId(String workflowDefinitionId) {
        return db().queryList(
                        FIND_BY_WORKFLOW, ps -> ps.setString(1, workflowDefinitionId), this::map);
    }

    private Workspace map(ResultSet rs) throws SQLException {
        Workspace w = new Workspace();
        w.setId(rs.getString(COL_ID));
        w.setName(rs.getString(COL_NAME));
        w.setDescription(rs.getString(COL_DESCRIPTION));
        w.setCreatedAt(rs.getLong(COL_CREATED_AT));
        return w;
    }
}
