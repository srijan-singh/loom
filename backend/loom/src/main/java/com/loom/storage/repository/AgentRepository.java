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

import com.loom.domain.AgentDefinition;
import com.loom.storage.DatabaseManager;

public class AgentRepository extends BaseRepository<AgentDefinition> {

    // column names
    private static final String COL_NAME = "name";
    private static final String COL_ROLE_DESCRIPTION = "role_description";
    private static final String COL_GUARDRAILS = "guardrails";
    private static final String COL_MODEL = "model";
    private static final String COL_SUGGESTED_TOOLS = "suggested_tools";
    private static final String COL_CREATED_AT = "created_at";
    private static final String COL_UPDATED_AT = "updated_at";

    // queries
    private static final String TABLE = "agent_definitions";

    private static final String SAVE =
            upsert(
                    TABLE,
                    COL_ID,
                    COL_NAME,
                    COL_ROLE_DESCRIPTION,
                    COL_GUARDRAILS,
                    COL_MODEL,
                    COL_SUGGESTED_TOOLS,
                    COL_CREATED_AT,
                    COL_UPDATED_AT);

    public AgentRepository(DatabaseManager db) {
        super(db, TABLE);
        setMapper(this::map);
    }

    /** Deletes the agent; past executions keep their record but no longer name it. */
    @Override
    public void delete(String id) {
        deleteAfter(
                id,
                "UPDATE agent_executions SET agent_definition_id = NULL"
                        + " WHERE agent_definition_id = ?");
    }

    public void save(AgentDefinition agent) {
        db().update(
                        SAVE,
                        ps -> {
                            ps.setString(1, agent.getId());
                            ps.setString(2, agent.getName());
                            ps.setString(3, agent.getRoleDescription());
                            ps.setString(4, agent.getGuardrails());
                            ps.setString(5, agent.getModel());
                            ps.setString(6, toJsonList(agent.getSuggestedTools()));
                            ps.setLong(7, agent.getCreatedAt());
                            ps.setLong(8, agent.getUpdatedAt());
                        });
    }

    private AgentDefinition map(ResultSet rs) throws SQLException {
        AgentDefinition a = new AgentDefinition();
        a.setId(rs.getString(COL_ID));
        a.setName(rs.getString(COL_NAME));
        a.setRoleDescription(rs.getString(COL_ROLE_DESCRIPTION));
        a.setGuardrails(rs.getString(COL_GUARDRAILS));
        a.setModel(rs.getString(COL_MODEL));
        a.setSuggestedTools(fromJsonList(rs.getString(COL_SUGGESTED_TOOLS)));
        a.setCreatedAt(rs.getLong(COL_CREATED_AT));
        a.setUpdatedAt(rs.getLong(COL_UPDATED_AT));
        return a;
    }
}
