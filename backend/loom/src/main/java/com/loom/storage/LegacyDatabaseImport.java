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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.sqlite.SQLiteConfig;

/**
 * Copies a database an earlier version left in the launch directory to the current location.
 * Meant to run while the caller holds the engine lock, so no other engine creates or opens the
 * destination meanwhile; it goes through the engine's own JDBC driver, so no {@code sqlite3}
 * executable is needed.
 *
 * <p>The source is never modified. Writes made to it after the copy are not carried over, and a
 * writer active during the copy fails the import, so that no half-current snapshot is published.
 */
@Slf4j
public final class LegacyDatabaseImport {

    private static final int BUSY_TIMEOUT_MILLIS = 10_000;

    private LegacyDatabaseImport() {}

    /** Does nothing when {@code source} is missing or {@code destination} already exists. */
    public static void run(Path source, Path destination) throws IOException, SQLException {
        if (!Files.isRegularFile(source) || Files.exists(destination)) {
            return;
        }
        Path parent = destination.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path tmp = parent.resolve(destination.getFileName() + ".importing");
        Files.deleteIfExists(tmp); // left by an interrupted import
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(BUSY_TIMEOUT_MILLIS);
        try (Connection conn =
                DriverManager.getConnection("jdbc:sqlite:" + source, config.toProperties())) {
            long before = dataVersion(conn);
            try (PreparedStatement ps = conn.prepareStatement("VACUUM INTO ?")) {
                ps.setString(1, tmp.toString());
                ps.execute();
            }
            if (dataVersion(conn) != before) {
                throw new IOException(
                        "The database "
                                + source
                                + " was written to while it was copied; stop every other Loom"
                                + " process and start again");
            }
            // Fails rather than replaces if the destination appeared in the meantime.
            Files.move(tmp, destination);
            log.info("Imported the database {} to {}", source, destination);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Changes whenever another connection commits to the database. */
    private static long dataVersion(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA data_version")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
