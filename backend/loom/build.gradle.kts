plugins {
    id("java")
    id("com.gradleup.shadow") version "9.0.0-beta4"
    id("com.diffplug.spotless") version "8.12.0"
    id("checkstyle")
}

group = "com.loom"
version = "1.0-SNAPSHOT"

val lombokVersion = project.property("lombokVersion").toString()
val jspecifyVersion = project.property("jspecifyVersion").toString()
val javalinVersion = project.property("javalinVersion").toString()
val jacksonVersion = project.property("jacksonVersion").toString()
val slf4jVersion = project.property("slf4jVersion").toString()
val sqliteJdbcVersion = project.property("sqliteJdbcVersion").toString()

val junitVersion = project.property("junitVersion").toString()
val mockitoVersion = project.property("mockitoVersion").toString()
val okhttpVersion = project.property("okhttpVersion").toString()
val assertjVersion = project.property("assertjVersion").toString()
val acpVersion = project.property("acpVersion").toString()

repositories {
    mavenCentral()
}

dependencies {
    // SSE
    implementation("io.javalin:javalin:$javalinVersion")

    // Databind
    implementation("com.fasterxml.jackson.core:jackson-databind:$jacksonVersion")

    // SQLite
    implementation("org.xerial:sqlite-jdbc:$sqliteJdbcVersion")

    // HTTP client for LLM providers
    implementation("com.squareup.okhttp3:okhttp:$okhttpVersion")

    // Agent Client Protocol client: drives coding agents (opencode, Gemini CLI, ...) over stdio
    implementation("com.agentclientprotocol:acp-core:$acpVersion")
    implementation("com.agentclientprotocol:acp-json-jackson2:$acpVersion")

    // Lombok dependency configuration
    compileOnly("org.projectlombok:lombok:$lombokVersion")
    annotationProcessor("org.projectlombok:lombok:$lombokVersion")
    compileOnly("org.jspecify:jspecify:$jspecifyVersion")

    // Logger
    implementation("org.slf4j:slf4j-simple:$slf4jVersion")

    // Required to use Lombok inside unit tests
    testCompileOnly("org.projectlombok:lombok:$lombokVersion")
    testAnnotationProcessor("org.projectlombok:lombok:$lombokVersion")
    testImplementation(platform("org.junit:junit-bom:$junitVersion"))
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testImplementation("org.mockito:mockito-core:$mockitoVersion")
    testImplementation("org.mockito:mockito-junit-jupiter:$mockitoVersion")
    testImplementation("io.javalin:javalin-testtools:$javalinVersion")
    testImplementation("com.squareup.okhttp3:mockwebserver:$okhttpVersion")
    testImplementation("org.assertj:assertj-core:$assertjVersion")

    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// ── Spotless: formatting + licence enforcement ─────────────────────────────

val licenseHeader = """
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
""".trimIndent()

spotless {
    java {
        // Enforce the Apache licence header on every .java file
        licenseHeader(licenseHeader)

        // Google Java Format keeps indentation at 2 spaces per its spec,
        // which is the de-facto standard formatter for Java at Google scale.
        // Use AOSP style (4-space indent) to match the project's existing code.
        googleJavaFormat("1.27.0").aosp().reflowLongStrings(false)

        // Remove any import that is no longer referenced.
        removeUnusedImports()

        // Enforce a canonical import order so diffs stay minimal:
        //   1. static imports (alphabetical)
        //   2. blank line
        //   3. all other imports (alphabetical, no sub-groups)
        // This mirrors what google-java-format produces after reformatting.
        importOrder("\\#", "", "java|javax", "com|org")

        // Trim trailing whitespace and ensure a single newline at EOF
        trimTrailingWhitespace()
        endWithNewline()
    }
}

// ── Checkstyle: structural + complexity enforcement ────────────────────────
//
// Spotless owns formatting (whitespace, indentation, import order).
// Checkstyle owns structure (complexity, coupling, naming, visibility).
// The two tools complement each other: Spotless auto-fixes, Checkstyle fails.

checkstyle {
    toolVersion = "10.21.4"
    configFile = file("config/checkstyle.xml")
    // Treat every violation as an error so the build fails on any new issue.
    isIgnoreFailures = false
    // Include main sources only; test sources are suppressed in checkstyle.xml.
    sourceSets = listOf(project.sourceSets.main.get())
}

// Attach both gates to the standard `check` lifecycle so
//   ./gradlew check   runs format validation + structural analysis + tests.
tasks.named("check") {
    dependsOn("spotlessCheck")
    dependsOn("checkstyleMain")
}

tasks.test {
    useJUnitPlatform {
        excludeTags("integration")
    }
    jvmArgs("-Dnet.bytebuddy.experimental=true")
}

val integrationTest by tasks.registering(Test::class) {
    description = "Runs integration tests against a live loom-engine.jar + Ollama instance."
    group = "verification"

    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath

    useJUnitPlatform {
        includeTags("integration")
    }

    // Resolve coordinates for the live engine: env var (CI) takes precedence,
    // then the matching -D system property (local developer run), then "".
    // This lets developers run:
    //   ./gradlew integrationTest \
    //       -Dloom.integration.baseUrl=http://localhost:7070 \
    //       -Dloom.integration.token=<token>
    // without having to export environment variables.
    val baseUrl = System.getenv("LOOM_INTEGRATION_BASE_URL")
        ?: System.getProperty("loom.integration.baseUrl", "")
    val token = System.getenv("LOOM_INTEGRATION_TOKEN")
        ?: System.getProperty("loom.integration.token", "")
    systemProperty("loom.integration.baseUrl", baseUrl)
    systemProperty("loom.integration.token",   token)

    jvmArgs("-Dnet.bytebuddy.experimental=true")

    // Do NOT attach to the check lifecycle.
    // integrationTest is invoked explicitly by the CI integration job only.
    shouldRunAfter(tasks.test)
}

tasks.shadowJar {
    archiveBaseName.set("loom-engine")
    archiveClassifier.set("")
    archiveVersion.set("")
    manifest {
        attributes["Main-Class"] = "com.loom.Main"
    }
}