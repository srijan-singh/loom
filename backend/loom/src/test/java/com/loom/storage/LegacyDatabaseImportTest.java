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

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LegacyDatabaseImportTest {

    @TempDir Path dir;

    private static void seed(Path db, String value) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t (v TEXT)");
            st.execute("INSERT INTO t VALUES ('" + value + "')");
        }
    }

    private static String value(Path db) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT v FROM t")) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    void copiesTheDatabaseIntoAPathWithAnApostropheAndLeavesNoTempFile() throws Exception {
        Path source = dir.resolve("old.db");
        seed(source, "history");
        Path dest = dir.resolve("o'brien").resolve("loom.db");

        LegacyDatabaseImport.run(source, dest);

        assertThat(value(dest)).isEqualTo("history");
        assertThat(value(source)).isEqualTo("history");
        try (var siblings = Files.list(dest.getParent())) {
            assertThat(siblings).containsExactly(dest);
        }
    }

    @Test
    void keepsASourceNamedLikeAStagingFile() throws Exception {
        Path source = dir.resolve("loom.db.importing");
        seed(source, "history");
        Path dest = dir.resolve("loom.db");

        LegacyDatabaseImport.run(source, dest);

        assertThat(value(dest)).isEqualTo("history");
        assertThat(value(source)).isEqualTo("history");
    }

    @Test
    void neverReplacesAnExistingDestination() throws Exception {
        Path source = dir.resolve("old.db");
        seed(source, "old");
        Path dest = dir.resolve("loom.db");
        seed(dest, "current");

        LegacyDatabaseImport.run(source, dest);

        assertThat(value(dest)).isEqualTo("current");
    }

    @Test
    void doesNothingWithoutASource() throws Exception {
        Path dest = dir.resolve("loom.db");

        LegacyDatabaseImport.run(dir.resolve("missing.db"), dest);

        assertThat(Files.exists(dest)).isFalse();
    }
}
