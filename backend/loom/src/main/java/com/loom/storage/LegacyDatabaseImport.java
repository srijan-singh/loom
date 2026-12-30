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
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.sqlite.SQLiteConfig;

/**
 * Copies a database an earlier version left in the launch directory to the current location. Meant
 * to run while the caller holds the engine lock, so no other engine creates or opens the
 * destination meanwhile; it goes through the engine's own JDBC driver, so no {@code sqlite3}
 * executable is needed.
 *
 * <p>The source is never modified. The import works on a private copy of the source and its journal
 * files, so SQLite can recover an interrupted write there. Writes made to the source after the copy
 * are not carried over, and a writer active during the copy fails the import, so that no
 * half-current snapshot is published.
 */
@Slf4j
public final class LegacyDatabaseImport {

    private static final int BUSY_TIMEOUT_MILLIS = 10_000;
    private static final List<String> SIDE_FILES = List.of("-journal", "-wal");

    private LegacyDatabaseImport() {}

    /** Does nothing when {@code source} is missing or {@code destination} already exists. */
    public static void run(Path source, Path destination) throws IOException, SQLException {
        if (!Files.isRegularFile(source) || Files.exists(destination)) {
            return;
        }
        Path parent = destination.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        // A fresh directory of its own: nothing existing, the source included, can share its names.
        Path work = Files.createTempDirectory(parent, ".importing-");
        try {
            Path copy = work.resolve("source.db");
            Path out = work.resolve("out.db");
            List<String> before = fingerprint(source);
            for (String suffix : SIDE_FILES) {
                Path side = Path.of(source + suffix);
                if (Files.isRegularFile(side)) {
                    Files.copy(side, Path.of(copy + suffix));
                }
            }
            Files.copy(source, copy);
            if (!before.equals(fingerprint(source))) {
                throw writtenTo(source);
            }
            SQLiteConfig config = new SQLiteConfig();
            config.setBusyTimeout(BUSY_TIMEOUT_MILLIS);
            // Opening the copy for writing lets SQLite roll back or replay what the source left.
            try (Connection conn =
                            DriverManager.getConnection(
                                    "jdbc:sqlite:" + copy, config.toProperties());
                    PreparedStatement ps = conn.prepareStatement("VACUUM INTO ?")) {
                ps.setString(1, out.toString());
                ps.execute();
            }
            // Fails rather than replaces if the destination appeared in the meantime.
            Files.move(out, destination);
            log.info("Imported the database {} to {}", source, destination);
        } finally {
            deleteTree(work);
        }
    }

    private static IOException writtenTo(Path source) {
        return new IOException(
                "The database "
                        + source
                        + " was written to while it was copied; stop every other Loom"
                        + " process and start again");
    }

    /** Size and modification time of the database and its journal files. */
    private static List<String> fingerprint(Path source) throws IOException {
        List<String> state = new ArrayList<>();
        state.add(describe(source));
        for (String suffix : SIDE_FILES) {
            state.add(describe(Path.of(source + suffix)));
        }
        return state;
    }

    private static String describe(Path file) throws IOException {
        return Files.isRegularFile(file)
                ? Files.size(file) + "@" + Files.getLastModifiedTime(file)
                : "absent";
    }

    private static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Files.deleteIfExists(file);
            }
        }
        Files.deleteIfExists(dir);
    }
}
