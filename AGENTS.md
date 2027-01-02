# AGENTS.md

Guidance for coding agents (and people) working in this repository.
Checked against `main` at `b763222` (2026-12-27). If this file and the code disagree, the code wins: fix this file.

## What Loom is

A local-first desktop app for building and running workflows of AI agents: Flutter UI, a Java 21 engine run as a subprocess, and SQLite. The engine drives existing coding agents (OpenCode only in V1, D-016) over the Agent Client Protocol (ACP).

## Rules that shape every change

1. **Loom orchestrates; the coding agent executes.** No LLM calls, provider keys, tool loops, MCP client or skills inside Loom (DECISIONS D-009, D-010, D-011).
2. **One seam to agents.** Engine code depends on `engine/agent/AgentBackend`. ACP SDK types stay in `AcpAgentBackend` and `AgentConnection`.
3. **Logic lives in Java.** Flutter renders and manages the engine process.
4. **Never lose agent work.** Commit a worktree's changes to a `loom/*` branch before removing it. If that fails, keep the directory. Deleting sessions loses unmerged branches only after the user confirms (D-017).
5. **Local only.** The server binds `127.0.0.1` and every request needs `X-Loom-Token`.

## Layout

```
backend/loom/            Java engine. This is the Gradle root (none at the repo root)
  src/main/java/com/loom/
    Main.java            composition root (manual DI), engine lock, stdout handshake
    LoomEnv.java         every environment variable
    transport/           Javalin server, SSEManager, routes/
    engine/              WorkflowEngine, StateManager, worktrees, startup recovery
      graph/             validation and execution plans
      executor/          ChainExecutor, SupervisorExecutor
      template/          TemplateEngine, loader, assembler (built-in JSON templates)
      node/              NodeRunner (thread pool, timeouts)
      agent/             AgentBackend port, ACP adapter, permissions, reports
    storage/             DatabaseManager and repositories (plain JDBC)
    domain/  event/  auth/
  src/main/resources/db/schema/initialSchema.sql
frontend/lib/            main.dart, router/, services/, providers/, models/, ui/
DECISIONS.md             decision log (next entry: D-021)
```

## Commands

Backend, from `backend/loom` with JDK 21:

```bash
./gradlew test             # unit and BVT tests
./gradlew spotlessApply    # format
./gradlew check            # format check, Checkstyle, tests
./gradlew shadowJar        # build/libs/loom-engine.jar
./gradlew integrationTest  # needs a running engine with a model:
                           # LOOM_INTEGRATION_BASE_URL, LOOM_INTEGRATION_TOKEN
```

**CI does not run `check`**, so style failures pass CI. Run it yourself.

Run the engine on its own:

```bash
LOOM_REPO_ROOT=/path/to/scratch-repo \
java -jar build/libs/loom-engine.jar --agent-type opencode   # --agent-path /path/to/opencode for another binary
```

It prints `LOOM_PORT=` and then `LOOM_TOKEN=`. Only one engine can run per user (`~/.loom/engine.lock`). `--verify-agent` requires a real model reply before the agent counts as connected. Without `LOOM_REPO_ROOT`, agents work on whatever git repo you launched from.

Frontend, from `frontend` with Flutter 3.47.5 (build the JAR first):

```bash
flutter pub get
flutter analyze --no-fatal-infos
flutter test
flutter run -d macos       # or linux, windows
```

## Environment

| Variable | Default | Notes |
|---|---|---|
| `LOOM_PORT` | 7070 | The app picks a free port |
| `LOOM_DB_PATH` | `./loom.db` | The app uses `~/.loom/loom.db` |
| `LOOM_IMPORT_DB_PATH` | unset | One-time copy of an older database |
| `LOOM_REPO_ROOT` | launch directory | Git repo the agents work in |
| `LOOM_NODE_TIMEOUT_SECONDS` | 120 | Active time only, not queueing or permission waits |
| `LOOM_WORKER_THREADS` | 4 | Parallel supervisor workers |
| `LOOM_SUPERVISOR_MAX_ITER` | 10 | Supervisor rounds |

## How a run works

1. `POST /sessions` with `{workspaceId, workflowDefinitionId}`, then `POST /sessions/{id}/run` with `{prompt}` (202). A session runs once.
2. `WorkflowEngine` has `GraphResolver` validate the graph, then hands off to `ChainExecutor` or `SupervisorExecutor`.
3. `NodeRunner` runs each node. `AgentNodeExecutor` builds the prompt (role, input, workspace knowledge up to 50,000 chars), calls `AgentBackend`, and saves the execution and a report.
4. **Chain:** nodes run one at a time in a per-session worktree. A node runs if **any** incoming edge matches (OR join).
5. **Supervisor:** workers run in parallel, each in its own worktree, and are then merged. The supervisor steers with `{"done": bool, "dispatchTo": ["nodeId"], "message": "..."}`.
6. Progress goes out as server-sent events on `GET /events`.

Session status: `CREATED` → `RUNNING` → `COMPLETED`, `PARTIAL` or `FAILED`.

REST resources: `/agents`, `/workflows`, `/workspaces` (plus `/{id}/workflows`, `/{id}/knowledge`, `/{id}/knowledge/search?q=`, `/{id}/knowledge/{knowledgeId}`), `/templates` (plus `/{id}`, `/{id}/assemble`, `/{id}/apply`), `/sessions` (plus `GET|POST /{id}/messages` for the supervisor log and notes, `POST /{id}/decision/approve|override` (D-020), `PATCH /{id}` to rename, `POST /prune` with `{olderThanDays}` for retention, replying `{deleted, keptKnowledge, keptSessions, leftover}` (D-017), `/{id}/run`, `/cancel`, `/executions`, `/permissions/{requestId}/allow|deny`), `/health`. `/sessions/{id}/stop` duplicates `/cancel`; the app calls `/stop`.

## Contracts: change both sides together

- **Java and Dart models are mirrored by hand.** Test Dart parsing against JSON the engine really produces, nulls included.
- **Events** carry `eventType`, `sessionId`, `data` (which holds `nodeId`) and `timestampMs`. Null fields are omitted from events, but not from REST entities.
- **Startup handshake:** Flutter parses the `LOOM_PORT=` and `LOOM_TOKEN=` lines.
- **Schema:** edit `initialSchema.sql`. A change to an existing table also needs a new entry at the end of `DatabaseManager.MIGRATIONS` (never edit or reorder entries). Statements that depend on a newly added column (such as its index) must run after column setup on both fresh and existing databases; use a shared post-initialization step after `initSchema` and `migrate()` so fresh databases receive them too (they skip `DatabaseManager.MIGRATIONS`). The file is split on `;`, so keep semicolons out of comments.
- **Session names and retention (D-017):** `name` is written only by `SessionRepository.rename`, never by `save` (the engine saves stale copies). `number` is set once by `saveNew`. Show `name` or `Session #number` through `sessionTitles`, not by counting. Retention lives in the app (`StorageService`); the engine only prunes on request and never deletes `RUNNING` sessions. Deleting a session keeps its knowledge (label in `workspace_knowledge.source_session_label`, shown with a delete notice on the Knowledge tab) and deletes its branches and worktrees. Every route that deletes sessions takes a `SessionCleanup.Plan` first (`SessionGit`, implemented by `RepoSessionGit` over `WorktreeManager` and wired through `LocalServer.withSessionGit` in `Main`). Unmerged work makes the delete 409 `unmerged` until `?discardUnmerged=true`; retention skips such sessions (`keptSessions`). Git is cleaned after the database commit, so a failure is reported as `leftover`.
- **Sessions belong to their workflow (D-017):** the UI shows workflows, never bare sessions, so the dashboard lists workflows and sessions appear only under their workflow. A workflow belongs to one workspace (duplicate it to use it elsewhere; linking it to a second workspace is 409). `DELETE /workflows/{id}` deletes the workflow's sessions, answers 409 `conflict` while one runs or 409 `unmerged` (see above), and replies 200 `{deletedSessions, keptKnowledge, leftover}`. `DELETE /workspaces/{id}` also deletes the workspace's workflows and cleans git the same way. The app groups sessions by workflow (`groupByWorkflow`, `WorkflowGroups`) and deletes through `deleteWorkflow` and `deleteDiscarding`.
- **Contracts and supervisor control (D-020):** `WorkflowEdge.contract`/`verifyContract` and `metadata.supervisor` are read by `ChainExecutor.briefFor` and `SupervisorCharter.from`. The format check and the worker check are extra prompts in the same agent session, so `AgentBackend.endSession` (not `sendPrompt`) clears per-session state. `SupervisorDesk` owns the log (`session_messages`, `SUPERVISOR_MESSAGE`), notes and the held decision.
- **Executions:** `agent_executions` has one row per (session, node), so a later supervisor round overwrites it. `output` holds the transcript; `report` holds the agent's reply text.
- **Node ids** become parts of worktree paths and branch names. Keep them git-ref safe (no spaces).

## Style

- Java: google-java-format AOSP (4 spaces); licence header; no star imports; no fully qualified names in method bodies; `@Data` rather than separate Lombok accessor annotations. Limits: cyclomatic complexity 35, NPath 10,000,000, 900 lines per file, 220 per method. See `backend/loom/CODE_STYLE.md`.
- Dart: `flutter_lints`, Riverpod for state, `go_router` for navigation.

## Testing

- Java: JUnit 6, Mockito, AssertJ. `*BVT` classes are build verification tests. `@Tag("integration")` is left out of `test`.
- Use `MockAgentBackend` for engine tests, `FakeAcpAgent` for the ACP layer and `TestFixtures` for storage. Unit tests never call a real model.
- `OpencodeCapabilityClient` (GET-only, OpenCode 2.x, D-016) is tested against a fake `opencode` script. `OpencodeCapabilityClientIntegrationBVT` runs against a real binary when `LOOM_INTEGRATION_OPENCODE` points to an OpenCode 2.x executable.
- To fix a defect below, write the failing test first.

## Known defects at `b763222` (delete each line once fixed)

Reproduced against the engine classes:

- `SupervisorExecutor.parseSupervisorResponse`: any text before the JSON (prose or a code fence), or an extra key, means nothing is dispatched and the session ends `PARTIAL`. The prompt itself allows text before the JSON.
- `StateManager.resolveNextNodes`: an edge with no `condition` is never followed. `GraphResolver` accepts it, and the session ends `COMPLETED` with no agent run.
- `WorktreeManager.git` merges stderr into stdout, so a git warning reads as command output.
- A supervisor that fails on its first turn ends `PARTIAL`, not `FAILED`.
- A node id with a space stops a worker's changes being committed or merged.
- `POST /sessions` with an unknown workflow id stores null (the route replies with the bad id).
- The supervisor prompt lists its own reports as worker reports and repeats worker output.
- `GET /sessions` without `sort=recent` returns oldest first (the app now always sends `sort=recent`).

From reading the code (Flutter was not run):

- Dart reads `timestamp`; the engine sends `timestampMs`.
- The canvas runs with an empty prompt, and "New Workflow" only builds a one-agent chain.
- Nothing calls `saveRepoRoot`, so a Finder-launched app has no repo for agents.
- The engine is not stopped when the app quits, so it can keep holding the lock.
- `AcpAgentBackend` still knows the `claude` and `codex` launch commands, but `Main` rejects them in V1 (D-016). `codex` would launch the deprecated `@zed-industries/codex-acp` (replacement: `@agentclientprotocol/codex-acp`). Both `npx` adapters are unpinned.

## Which docs to trust

The code first, then `DECISIONS.md`. Out of date: `frontend/README.md` (build command, router note), parts of `ARCHITECTURE.md` (schema, event fields, node states) and the tool versions in `CODE_STYLE.md`. DeepWiki is indexed at `ed2b666`, before the workspace and canvas work.

## When a change alters the design

Add a `D-0xx` entry to `DECISIONS.md` and update `README.md` and `ARCHITECTURE.md` in the same PR.