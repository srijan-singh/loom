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

import lombok.extern.slf4j.Slf4j;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import com.loom.LoomEnv;

@Slf4j
public class DatabaseManager {

    // ── SAM interfaces ────────────────────────────────────────────────────────

    /** Binds parameters onto a {@link PreparedStatement}. */
    @FunctionalInterface
    public interface ParamBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    /** Maps a single {@link ResultSet} row to a domain object. */
    @FunctionalInterface
    public interface RowMapper<T> {
        T map(ResultSet rs) throws SQLException;
    }

    // ── construction ──────────────────────────────────────────────────────────

    private static final String SCHEMA_PATH = "/db/schema/initialSchema.sql";

    /** Schema version of {@code initialSchema.sql}, and of databases made before versioning. */
    private static final int BASE_VERSION = 1;

    /**
     * Upgrades for databases created by an earlier schema, oldest first; entry {@code i} takes the
     * schema from version {@code BASE_VERSION + i} to the next. {@code CREATE TABLE IF NOT EXISTS}
     * never alters an existing table, so every change to {@code initialSchema.sql} must also be
     * appended here (as one statement) — never edited or reordered once released.
     */
    private static final List<String> MIGRATIONS =
            List.of(
                    "ALTER TABLE sessions ADD COLUMN branch TEXT",
                    "DELETE FROM workspace_workflows WHERE rowid NOT IN"
                            + " (SELECT MIN(rowid) FROM workspace_workflows"
                            + " GROUP BY workspace_id, workflow_definition_id)",
                    "CREATE UNIQUE INDEX IF NOT EXISTS idx_workspace_workflows_pair"
                            + " ON workspace_workflows (workspace_id, workflow_definition_id)",
                    "ALTER TABLE sessions ADD COLUMN name TEXT",
                    "ALTER TABLE sessions ADD COLUMN number INTEGER",
                    "WITH ranked AS (SELECT id, ROW_NUMBER() OVER"
                            + " (PARTITION BY workspace_id ORDER BY started_at, id) AS rn"
                            + " FROM sessions)"
                            + " UPDATE sessions SET number = ranked.rn"
                            + " FROM ranked WHERE sessions.id = ranked.id",
                    "ALTER TABLE workspace_knowledge ADD COLUMN source_session_label TEXT",
                    "ALTER TABLE agent_definitions ADD COLUMN guardrails TEXT",
                    "ALTER TABLE agent_definitions ADD COLUMN model TEXT",
                    "ALTER TABLE agent_definitions ADD COLUMN suggested_tools TEXT");

    private final String jdbcUrl;

    public DatabaseManager() {
        this.jdbcUrl = "jdbc:sqlite:" + LoomEnv.LOOM_DB_PATH.getString();
        initSchema();
    }

    /** Test constructor — accepts an explicit file path (e.g. a temp file). */
    public DatabaseManager(String dbPath) {
        this.jdbcUrl = "jdbc:sqlite:" + dbPath;
        initSchema();
    }

    public Connection getConnection() throws SQLException {
        Connection conn = DriverManager.getConnection(jdbcUrl);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON");
        }
        return conn;
    }

    /** The connection of the transaction running on this thread, if any. */
    private final ThreadLocal<Connection> transaction = new ThreadLocal<>();

    /**
     * Runs {@code work} in one transaction: every {@link #update}, {@link #queryOne} and {@link
     * #queryList} on this thread inside it shares one connection. All take effect or none does. A
     * call made inside a transaction joins it.
     */
    public void inTransaction(Runnable work) {
        if (transaction.get() != null) {
            work.run();
            return;
        }
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            transaction.set(conn);
            try {
                work.run();
                conn.commit();
            } catch (RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                transaction.remove();
            }
        } catch (SQLException e) {
            throw new RuntimeException("transaction failed", e);
        }
    }

    /** The open transaction's connection, which stays open when closed, or a new connection. */
    private Connection acquire() throws SQLException {
        Connection conn = transaction.get();
        if (conn == null) {
            return getConnection();
        }
        return (Connection)
                Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("close")) {
                                return null;
                            }
                            try {
                                return method.invoke(conn, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
    }

    // ── query helpers ─────────────────────────────────────────────────────────

    /**
     * Executes an INSERT / UPDATE / DELETE statement.
     *
     * @param sql parameterised SQL string
     * @param binder lambda that binds {@code ?} parameters onto the statement
     */
    public int update(String sql, ParamBinder binder) {
        try (Connection conn = acquire();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("update failed: " + sql, e);
        }
    }

    /**
     * Runs each statement, in order and in one transaction, binding {@code id} as its only
     * parameter. All take effect or none does. Inside {@link #inTransaction} it joins that
     * transaction, whose owner commits or rolls back.
     */
    public void updateAllWithId(String id, String... statements) {
        inTransaction(
                () -> {
                    for (String sql : statements) {
                        try (Connection conn = acquire();
                                PreparedStatement ps = conn.prepareStatement(sql)) {
                            ps.setString(1, id);
                            ps.executeUpdate();
                        } catch (SQLException e) {
                            throw new RuntimeException("transaction failed for id " + id, e);
                        }
                    }
                });
    }

    /**
     * Executes a SELECT that returns at most one row.
     *
     * @param sql parameterised SQL string
     * @param binder lambda that binds {@code ?} parameters
     * @param mapper lambda that converts a {@link ResultSet} row to {@code T}
     * @return the mapped value, or {@link Optional#empty()} if no row matched
     */
    public <T> Optional<T> queryOne(String sql, ParamBinder binder, RowMapper<T> mapper) {
        try (Connection conn = acquire();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return Optional.of(mapper.map(rs));
            }
        } catch (SQLException e) {
            throw new RuntimeException("queryOne failed: " + sql, e);
        }
        return Optional.empty();
    }

    /**
     * Executes a SELECT that returns zero or more rows.
     *
     * @param sql parameterised SQL string
     * @param binder lambda that binds {@code ?} parameters
     * @param mapper lambda that converts each {@link ResultSet} row to {@code T}
     * @return list of mapped values (never {@code null})
     */
    public <T> List<T> queryList(String sql, ParamBinder binder, RowMapper<T> mapper) {
        List<T> result = new ArrayList<>();
        try (Connection conn = acquire();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(mapper.map(rs));
            }
        } catch (SQLException e) {
            throw new RuntimeException("queryList failed: " + sql, e);
        }
        return result;
    }

    private void initSchema() {
        try (Connection conn = getConnection();
                Statement stmt = conn.createStatement()) {

            boolean existing = tableExists(stmt, "sessions");
            String schemaSQL = loadSchemaFromResource();

            // One transaction for the tables and the version, so a crash between them cannot
            // leave a fresh database that a later migration tries to alter again.
            conn.setAutoCommit(false);
            try {
                // Split by semicolon and execute each statement.
                // Strip leading comment lines from each chunk before checking emptiness —
                // a chunk that starts with "-- comment\nCREATE TABLE..." is valid SQL.
                String[] statements = schemaSQL.split(";");
                for (String sql : statements) {
                    String trimmed = sql.trim();
                    // Remove leading comment lines so the DDL beneath them is not skipped
                    trimmed = trimmed.replaceAll("(?m)^--[^\n]*\\n?", "").trim();
                    if (!trimmed.isEmpty()) {
                        stmt.executeUpdate(trimmed);
                    }
                }

                migrate(stmt, existing);
                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            }

            log.info("Database schema initialized successfully");

        } catch (SQLException e) {
            log.error("Failed to initialize database schema", e);
            throw new RuntimeException("Database initialization failed", e);
        } catch (IOException e) {
            log.error("Failed to load schema file from resources", e);
            throw new RuntimeException("Schema file not found", e);
        }
    }

    private static boolean tableExists(Statement stmt, String table) throws SQLException {
        try (ResultSet rs =
                stmt.executeQuery(
                        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '"
                                + table
                                + "'")) {
            return rs.next();
        }
    }

    /**
     * Brings a database made by an older schema up to date and records the version in {@code PRAGMA
     * user_version}. A fresh database already has the latest shape and only gets the version.
     */
    private void migrate(Statement stmt, boolean existing) throws SQLException {
        int target = BASE_VERSION + MIGRATIONS.size();
        int version = target;
        if (existing) {
            try (ResultSet rs = stmt.executeQuery("PRAGMA user_version")) {
                version = Math.max(rs.getInt(1), BASE_VERSION);
            }
        }
        if (version > target) {
            throw new SQLException(
                    "database schema version "
                            + version
                            + " is newer than this engine supports ("
                            + target
                            + ")");
        }
        for (int i = version - BASE_VERSION; i < MIGRATIONS.size(); i++) {
            log.info("Migrating database schema to version {}", BASE_VERSION + i + 1);
            stmt.executeUpdate(MIGRATIONS.get(i));
        }
        stmt.executeUpdate("PRAGMA user_version = " + target);
    }

    private String loadSchemaFromResource() throws IOException {
        try (InputStream is = getClass().getResourceAsStream(SCHEMA_PATH)) {
            if (is == null) {
                throw new IOException("Schema resource not found: " + SCHEMA_PATH);
            }
            try (BufferedReader reader =
                    new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                return reader.lines().collect(Collectors.joining("\n"));
            }
        }
    }
}
