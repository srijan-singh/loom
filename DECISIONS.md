# Decisions

This document records the key product and technical decisions made for Loom. Each entry captures the context, the options considered, and the reasoning behind the choice. It is a living document — decisions are never deleted, only superseded.

---

## D-001 — Why build another AI project?

**Status:** Accepted; positioning refined by D-012

**Context**  
Existing multi-agent orchestration tools (AutoGen, CrewAI, LangGraph, etc.) are either SaaS (data leaves the machine, vendor lock-in, opaque internals) or developer-only libraries (no UI, steep learning curve, not usable by non-technical people).

**Decision**  
Build a local-first desktop application that lets anyone — regardless of technical background — compose and run AI agent workflows using their own AI keys and their own tools, with full transparency into what is happening at every step.

**Consequences**  
- No network dependency beyond the user's own coding agent and the MCP servers it uses.
- We own the full execution environment, which makes auditability and determinism achievable.
- Distribution complexity (packaging for macOS, Windows, Linux) is our problem to solve.

---

## D-002 — Backend: Java

**Status:** Accepted

**Context**  
The core engine needs to be robust, long-running, and easy to reason about. It will handle concurrent agent executions, SQLite persistence, HTTP serving, and LLM streaming.

**Decision**  
Use Java for the backend subprocess.

**Rationale**
- Battle-tested concurrency primitives (threads, executors)
- Strong ecosystem for HTTP servers (Javalin), SQLite (JDBC), and JSON
- Zero learning curve for the primary author
- Predictable performance and straightforward debugging

**Alternatives considered**
- *Node.js* — fast to write, but async callback complexity at scale; weaker typing
- *Python* — popular in the AI space, but packaging and distribution complexity across platforms; CPU-bound parallelism is also weaker for any future compute-intensive tasks
- *Go* — compelling, but steeper learning curve and smaller ecosystem for HTTP + DB

---

## D-003 — UI: Flutter

**Status:** Accepted

**Context**  
The app must ship on macOS, Windows, and Linux from a single codebase. The UI needs a canvas (workflow graph), live streaming output panels, and standard CRUD screens.

**Decision**  
Use Flutter for the UI layer.

**Rationale**
- Write once, deploy anywhere — one codebase for all desktop targets
- Mature widget system capable of building a custom canvas
- Good process management APIs for spawning the Java subprocess
- Strong performance for UI-heavy screens

**Alternatives considered**  
- *Electron + React* — larger bundle size, higher memory footprint, slower startup
- *Tauri + React* — compelling, but Rust backend is a learning curve; Flutter canvas ecosystem is stronger

---

## D-004 — Database: SQLite

**Status:** Accepted

**Context**  
All data (agent definitions, workflows, session history, workspace knowledge) must be persisted locally. The user must be able to back it up trivially.

**Decision**  
Use a single SQLite file on the user's machine.

**Rationale**
- Zero server setup
- Single file = trivial backup, copy, and restore
- More than sufficient for single-user local workloads
- JDBC driver is a first-class Java citizen

**Alternatives considered**  
- *Embedded PostgreSQL* — overkill for single-user; heavy to package
- *H2* — Java-native but less portable and less familiar for inspection with external tools

---

## D-005 — System design philosophy: explicit, traceable, deterministic

**Status:** Accepted

**Context**  
AI systems are notoriously hard to debug. Errors can be silent, context-dependent, and non-reproducible. The system design must fight this directly.

**Decision**  
The entire system is designed around four explicit rules:

1. **Single responsibility per agent** — each agent has one role and one job; failures are localised
2. **Isolated context per execution** — each agent execution receives its own scoped context; no shared mutable state between agents
3. **Explicit, human-readable contracts** — the workflow JSON, SSE event payloads, and agent reports are all designed to be readable without tooling
4. **System adapts to the problem** — templates and conditional workflow assembly mean the system configures itself to the user's available tools, rather than forcing the user to match a fixed topology

**Consequences**  
- Every execution produces a written report (the "death report") that can be inspected after the fact
- The SSE event stream gives full real-time visibility into what every agent is doing
- Debugging a failed session means reading a report, not parsing logs

---

## D-006 — Flutter/Java communication: REST + SSE

**Status:** Accepted

**Context**  
Flutter (UI) and Java (engine) run as separate processes on the same machine. They need a communication channel for two distinct patterns: request/response (CRUD) and push (live execution updates).

**Decision**  
- **REST over localhost** for all CRUD operations (agents, workflows, workspaces)
- **Server-Sent Events (SSE)** for the live execution event stream

**Rationale**
- REST is stateless, easy to test, and maps cleanly to the CRUD surface
- SSE is simpler than WebSockets for a unidirectional push channel; it uses a long-lived HTTP connection and avoids the WebSocket upgrade, making it trivially compatible with standard HTTP tooling
- Both use standard HTTP — no custom serialization, no binary protocol, easy to inspect with curl

**Alternatives considered**  
- *WebSockets* — bidirectional, but Flutter → Java commands fit REST better; SSE is sufficient for engine → Flutter events
- *gRPC* — type-safe and efficient, but adds proto compilation complexity and tooling overhead

---

## D-007 — Agent output: written reports saved to workspace knowledge

**Status:** Accepted

**Context**  
In a multi-agent workflow, later agents need context from earlier agents. Passing the full output of every agent through the prompt chain would exceed context windows and create tight coupling between agents.

**Decision**  
Every agent, upon completion, writes a structured "death report" (task, tools called, result, status) to the workspace's `workspace_knowledge` store. Subsequent agents fetch only the reports relevant to their task, scoped to the current workspace.

**Rationale**
- Keeps individual prompt sizes manageable
- Decouples agents — they communicate through an artifact store, not direct message passing
- Reports are human-readable and inspectable in the Knowledge tab
- Natural audit trail

---

## D-008 — LLM provider: database-managed connections, per-execution instantiation

**Status:** Superseded by D-009 (the whole LLM stack described here has been removed)

**Context**  
The original LLM layer had two hardcoded provider classes (`ClaudeProvider`, `GPTProvider`) selected at startup via a `LLM_PROVIDER` environment variable, with API keys and model names read from `LoomEnv`. This model had three problems: (1) the user had no way to change the LLM provider without restarting the process and editing environment variables; (2) only one provider could be active at a time — different agents could not use different models; (3) adding a new provider required a code change.

**Decision**  
Replace the provider-per-env-var model with database-managed LLM connections and per-execution provider instantiation.

- **`llm_connections` table** — stores named connections (`name`, `baseUrl`, `apiKey`, `model`, `isDefault`, `createdAt`). Any OpenAI Chat Completions-compatible endpoint can be registered. The user manages connections at runtime via `POST/GET/DELETE /llm/connections` and `PATCH /llm/connections/{id}/default`.
- **`OpenAICompatibleProvider`** — a single implementation of `LLMGateway` that accepts `baseUrl`, `apiKey`, and `model` via constructor injection. No environment variables are read. Any registered connection can be used by constructing a provider from it.
- **`LLMProviderFactory`** — now a thin startup check only: calls `repo.findDefault()`; if a default connection exists, returns `new OpenAICompatibleProvider(config)`; otherwise returns `MockLLMProvider` with a warning log. The factory is no longer the source of truth for which connection is active at runtime.
- **Per-execution resolution in `AgentRuntime`** — at execution time, `resolveGateway(agent)` reads `agent.getLlmConnectionId()`: if non-null, calls `llmConnectionRepo.findById()`; if null, calls `findDefault()`. A fresh `OpenAICompatibleProvider` is constructed from the resolved connection and used for that execution only. If neither lookup finds a connection, the startup-wired gateway (Mock or the startup default) is used as the fallback.
- **`AgentDefinition.llmConnectionId`** — a nullable foreign key. When set, the agent always uses that specific connection regardless of which connection is currently the default. When null, the default connection is used at execution time.

**Consequences**  
- LLM connections are managed at runtime with no process restart required.
- Individual agents can be pinned to specific models/endpoints.
- The `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `LLM_PROVIDER`, `OPENAI_MODEL`, and `ANTHROPIC_MODEL` env vars are removed from `LoomEnv`; the backend no longer reads credentials from the environment.
- `ClaudeProvider.java` and `GPTProvider.java` are deleted; `OpenAICompatibleProvider` replaces both.
- Known deferred issue: each execution creates a new `OkHttpClient` (thread pool + connection pool). Under sustained load this leaks threads. A shared client injected into `AgentRuntime` is planned for v2.

**Alternatives considered**
- *Keep env-var model, add hot-reload* — could not support per-agent provider selection and still required process configuration changes.
- *Abstract `ProviderFactory` with registered implementations* — adds indirection with no benefit; all supported providers today use the same OpenAI-compatible wire format.

---

## D-009 — Replace custom LLM execution loop with an `AgentBackend` port delegating to a mature agent runtime

**Status:** Accepted
**Supersedes:** D-008

**Context**
The original `AgentRuntime` / `LLMGateway` stack implemented the full agent execution loop inside Loom: LLM streaming, tool-call handling, permission gating, context assembly, multi-turn follow-up, and report writing. This was necessary when no mature, local-first agent runtime existed. As of late 2026 two credible options have emerged:

- **ACP (Agent Client Protocol)** — an open JSON-RPC-over-stdio protocol (created by Zed) between a client and a coding agent, with an official Java SDK (`com.agentclientprotocol:acp-core`). Spoken natively by OpenCode, Gemini CLI and Cursor, and through adapters by Claude Code and Codex. (Not to be confused with IBM/BeeAI's Agent Communication Protocol, a REST protocol that coding agents do not speak.)
- **opencode** — a local agent server with a minimal HTTP `/serve` API; supports tool calls and permission requests natively.

Maintaining Loom's own LLM loop means: (a) owning every edge case in multi-turn tool-call handling; (b) keeping the streaming SSE parser current with provider API changes; (c) building permission gating from scratch; (d) no path to running fully local open-weight models without custom adapter code per model family.

**Decision**
Introduce an `AgentBackend` port that the workflow engine calls per node execution. All agent intelligence — LLM calls, tool execution, permission flows — is delegated to the backend implementation. Loom becomes the orchestration and observability layer; it no longer owns the agent execution loop.

The interface:

```java
public interface AgentBackend {
    String createSession(AgentSessionRequest request) throws AgentBackendException;
    void sendPrompt(String sessionId, String prompt, AgentEventSubscriber subscriber);
    void abort(String sessionId);
    void persistExecution(String sessionId, String worktreePath);
}
```

`NodeRunner` calls `AgentNodeExecutor.abortNode`, which calls `abort(backendSessionId)`, on timeout before cancelling the future, so the backend has a chance to clean up. `PermissionStore` holds a `CompletableFuture<PermissionDecision>` per request id; the HTTP routes `POST /sessions/:id/permissions/:requestId/allow` and `.../deny` resolve it, unblocking the agent thread.

`MockAgentBackend` (test sources only) replaces `MockLLMProvider` for offline tests: it emits a configurable event sequence through the same `AgentEventSubscriber` channel, with `failOnSessionId` and `setEventSequence` hooks.

`WorktreeManager` runs the git worktree operations via `ProcessBuilder`, and `SessionWorkspaces` decides where agents work. Every session gets a worktree on its own branch, `loom/session-<id>`, so the user's checkout is never edited; the session's result is that branch (a session that changes nothing leaves no branch). Sequential nodes work in it directly. Each parallel SUPERVISOR worker gets a further worktree branched from the session's current state; when the batch ends, the workers that completed are merged into the session branch in the order they ended, and the supervisor is told which merged. A worker that failed, or whose changes conflict, is not merged: its work stays on its own `loom/*` branch for the user. The session starts from the repository's last commit, so uncommitted changes in the user's checkout are not seen by agents.


If the engine dies mid-session, `StartupReconciler` finds the leftover `session-<id>` worktree at the next start, commits whatever the agents had written to `loom/session-<id>`, and removes the directory (and the branch too, if nothing was written).

"Nothing was written" is decided against the commit the branch was cut from, which is recorded in the repository's config as `branch.<name>.loomBase` when the session starts; a branch whose tip is still there is deleted, any other (or one with no recorded start) is kept. Commits an agent made on a detached HEAD, or on a branch of its own, in the session worktree are saved on `loom/session-<id>-head-<millis>` (or reported under their own branch) rather than lost with the worktree. A worktree that cannot be saved is kept for the next startup. Only one engine may run per `~/.loom`: it takes an exclusive lock on `~/.loom/engine.lock` before startup recovery, and exits if another process holds it. Cancelling a session is refused once the executor has decided its outcome, so a late cancel can no longer turn a finished session into a cancelled one.

**Removal of the old stack (done):** `LLMGateway`, `AgentRuntime`, `AgentRunner`, `OpenAICompatibleProvider`, `MockLLMProvider`, `ContextBuilder`, `LLMRequest`, `LLMResponse`, `LLMMessage`, `ProviderConfig`, `LLMConnection`, `LLMProviderFactory`, `LLMRoutes` and `LLMConnectionRepository` are deleted, along with the `llm_connections` table and `AgentDefinition.llmConnectionId` in the schema. `AgentNodeExecutor` runs each node through the backend. The schema was changed in place with no migration, because Loom is not yet in production; delete any local dev database created before this change.

**First real adapter:**
- **`AcpAgentBackend`.** One adapter covers every agent the onboarding screen offers; `OpencodeAgentBackend` would cover only opencode. The engine owns one long-lived `AcpAgentBackend` (`AgentConnection`), initialized at startup from `--agent-type` / `--agent-path` and reported on `GET /health`; `--verify-agent` additionally requires a real model answer (used once during onboarding). Verified end to end against `opencode acp` with a local Ollama model (`AgentIntegrationBVT`); the Claude Code and Codex launch commands (`npx` ACP adapters) are not yet verified.

**Consequences**
- `AgentBackend` is the only execution API `AgentNodeExecutor` needs; it carries no knowledge of LLMs, tool schemas, or conversation history.
- `EventTranslator` is the single place that maps raw backend events to Loom SSE event types — unknown types are logged and dropped; no crash.
- Loom no longer talks to any LLM endpoint itself; the user's chosen coding agent owns model configuration and credentials.
- `AgentExecution` gains `backendSessionId` and `worktreePath` for crash recovery.

**Alternatives considered**
- *Keep the internal loop, add an adapter layer* — defers the problem; still requires maintaining the LLM streaming parser and tool-call multi-turn logic.
- *Embed a local Python agent (e.g. LangChain)* — heavy runtime dependency; cross-platform packaging complexity; no clean Java API.

---

## D-010 — MCP and tooling are owned by the coding agent; Loom has no MCP code

**Status:** Accepted
**Related:** D-009, issues #12 and #13

**Context**
Iteration 6 planned a Loom-side MCP client (tool listing, tool execution, `GET /mcps/:id/tools`) and an MCP tools display in the Library. Since D-009, the coding agent executes tools itself and manages its own MCP servers.

**Decision**
Loom does not connect to MCP servers and does not model them. The same holds for skills (D-011). The `com.loom.mcp` package (`MCPClient`, `StubMCPClient`, `MCPToolCall`, `MCPToolResult`, `MCPToolDefinition`, `MCPConnectionManager`) is deleted, and so are the MCP *connection records* (`MCPConnection`, `MCPStatus`, `mcp_connections`, `MCPRoutes`, the Library MCP tab) and each agent's `allowedMcpIds` (column, API field and Library selector). Loom never enforced that selection, and the agent session opens with no MCP servers, so keeping it implied a restriction that did not exist. Tool and MCP configuration lives in the coding agent.

**Consequences**
- No tool enumeration endpoint, MCP records or tools UI. Loom only *observes* the agent's tool calls as events.
- Templates cannot match on tools or skills.
- Schema changed in place: delete dev databases created before this change (copy them first).

---

---

## D-011 — Skills and other agent-domain concepts are owned by the coding agent

**Context**
Loom stored skills (markdown prompts with tags), let an agent definition reference one, and prepended the skill's content to the first prompt of each session. Skills, like tools and MCP servers (D-010), are configured in and executed by the coding agent, which has its own skill and instruction mechanisms. A parallel Loom-side copy duplicates them and can drift from what the agent really uses.

**Decision**
Loom has no skills. `Skill`, `SkillRepository`, `SkillRoutes`, the `skills` table, `AgentDefinition.skillId`, `AgentSessionRequest.skillContent`, the ACP backend's prepended-skill handling and the Library Skills tab and editor are removed. An agent definition is only a Loom workflow role: a name and a role description that becomes the start of the node's prompt.

**Consequences**
- Anything the coding agent owns (skills, tools, MCP servers, model credentials) is configured in the coding agent, not in Loom.
- Loom owns orchestration: workflows, sessions, executions, reports, workspace knowledge and the permission handoff.
- Schema changed in place: delete dev databases created before this change (copy them first).

---

## D-012 — Project positioning: human-centric orchestration and observation

**Status:** Accepted
**Refines:** D-001
**Related:** D-009, D-010, D-011

**Context**
D-001 framed Loom as a local-first desktop application where users bring their own AI keys and their own tools. Since D-009 to D-011, Loom no longer runs agents, holds credentials, or models tools, MCP servers and skills. The coding agent, driven over ACP, owns all of that. Loom's remaining responsibility is orchestration and observation, so "local-first" and "bring your own keys and tools" no longer describe what Loom does or what makes it different.

**Decision**
Position Loom as "a human centric application for building and running your own AI agent workforce: assemble agents into supervisor/worker workflows on a visual canvas and watch them execute in real time". The human stays in control and can see every step, including deciding permission requests. Local storage (SQLite on the user's machine) remains, but it is a property of the design and no longer the headline.

**Consequences**
- D-001's goals (transparency, no SaaS lock-in, usable by non-developers) stand; only the framing and the claims about keys and tools change.
- `README.md` and `ARCHITECTURE.md` use the human-centric wording. The "Local first" principle is kept as principle #2.
- Loom makes no claim about credential or tool handling. Those are the coding agent's concern.
- Earlier decisions are left as written; they record how the project evolved.

---

## D-013 — Deleting a workspace deletes its sessions, executions and knowledge

**Status:** Accepted
**Related:** D-007

**Context**
The workspace detail screen has a Delete action. Deleting a single session keeps the workspace knowledge it wrote (it only loses its link to the execution), because knowledge belongs to the workspace. Deleting the workspace itself leaves nothing for that knowledge to belong to.

**Decision**
`DELETE /workspaces/{id}` removes the workspace together with its knowledge, sessions, agent executions and workflow links, in one transaction. It answers 409 while any of its sessions is running. The UI asks for confirmation and states that sessions and knowledge are deleted too.

**Consequences**
- Deletion is the one place audit history is destroyed, and only on an explicit, confirmed user action.
- Workflow definitions are shared and are not deleted, only unlinked.
- Superseded by D-017: the branches and worktrees of deleted sessions are now removed, and unmerged work blocks the delete until the user agrees to lose it.

---

## D-014 — Templates are capability-based and client-supplied; `apply` creates the agent definitions

**Status:** Accepted
**Related:** D-009, D-010, D-011

**Context**
Templates assemble a workflow from what the user has available. Since D-010 and D-011, Loom cannot read tools, MCP servers or skills: the coding agent owns them.

**Decision**
A template declares capabilities (for example `GITHUB`, `FIGMA`) and conditional nodes that depend on them. The client sends the capabilities the user selected as a `UserContext`; Loom never discovers them. `requiredCapabilities` is display metadata, and the client does the matching, so the API returns no `compatible` or `connectedMcps`. `assemble` returns an unsaved `WorkflowDefinition` with no `agentDefinitionId`s; each node's role text is in `metadata.agentRoles` (node id to role). `apply` creates one `AgentDefinition` per node except START and END (name = node label, role description = that text), saves the workflow with those ids and links it to the workspace. All of these writes happen in one transaction: if a step fails, they are all rolled back.

**Consequences**
- Built-in templates are JSON files in `resources/templates/`; adding one also means adding its id to `TemplateLoader`. There is no custom template upload.
- Applying a template twice creates two sets of agent definitions.
- Search of workspace knowledge is a case-insensitive substring match (SQLite `LIKE`, ASCII case folding only).

---

## D-015 — Live agent capability discovery (`GET /agent/capabilities`)

**Status:** Accepted
**Supersedes:** the "client-supplied, no discovery" part of D-014
**Amends:** D-010 (the "templates cannot match on tools or skills" consequence)
**Related:** D-009, D-011

**Context**
D-014 assumed Loom could never see what the coding agent has connected, so the user had to manually declare capabilities when applying a template. Asking the connected agent live lets the template screen show real compatibility without Loom storing or managing MCP servers, tools, or skills.

**Decision**
`AgentBackend` exposes `capabilities()` (served on `GET /agent/capabilities`), returning `{agent, source, mcpServers, commands}` where `source` is `cli`, `acp`, or `unknown` (D-016 adds `http`). Capabilities are live and never persisted: `AcpAgentBackend` caches results in memory for 12 seconds with request de-duplication, and captures ACP `AvailableCommandsUpdate` notifications. In v1, live capability discovery is tested **only with OpenCode** (via `opencode mcp list` and ACP commands). Claude Code and Codex are not verified, so for them `GET /agent/capabilities` returns `source: "unknown"` with empty lists, and the template screen shows `unknown` for every requirement rather than guessing. Client-side matching in Flutter compares `requiredCapabilities` against the live server and command names.

**Consequences**
- Loom still does not store, model, or configure MCP servers, tools, or skills.
- Applying a template still creates a new workflow and never overwrites an existing one.
- Supporting Claude Code or Codex capability discovery later only requires implementing their CLI/ACP probes inside `AgentCapabilityProbe`.

---

## D-016 — ACP stays for execution; OpenCode's HTTP API is used read-only for capability discovery; OpenCode is the only agent in V1

**Status:** Accepted and implemented.
**Related:** D-009 (chose ACP; its multi-agent scope is narrowed here), D-015 (capability discovery)

**Context**
The proposal was to drop ACP and make OpenCode's HTTP server (`opencode serve`) Loom's primary integration: Loom needs runtime ownership, not protocol interoperability. Before committing, I checked whether that API gives the engine the session, permission, cancellation and event-recovery guarantees it needs, and which parts are stable. I ran OpenCode 1.19.6 and 2.7.0 (released 2026-12-29) with real sessions.

D-009 chose ACP because it is an open, versioned protocol with an official Java SDK, spoken by OpenCode natively and by Claude Code and Codex through adapters, and it needs no port, credential or server lifecycle.

**Findings**
- **Capability.** Both versions can do everything the engine needs: create a session in a worktree, queue a prompt, list and answer pending permissions, interrupt a turn, and re-read the transcript. Three things are better than ACP: pending permissions survive a reconnect, sessions survive an engine crash, and MCP servers can be listed without parsing CLI output.
- **No stable API.** 1.19.6 (`/session`) and 2.7.0 (`/api/*`) are incompatible, six weeks apart. The 2.x spec is titled "Experimental HttpApi surface", version `0.0.1`, with about half its operations marked experimental. A client cannot read compatibility from it.
- **Events are volatile.** Neither version replays missed events. Recovery means re-reading messages, running sessions and pending permissions, so Loom would own that reconciliation.
- **Security.** Both bind `127.0.0.1` and use HTTP Basic auth. 1.x has no auth unless a password is set, and 2.x prints a generated one to its log. Loom would have to always set its own.
- **Not tested:** unanswered permissions held for a long time, a server crash mid-turn, parallel sessions, Windows.

**Decision**
1. **Execution stays on ACP.** `AcpAgentBackend` and `opencode acp` keep handling sessions, prompts, permissions and cancellation. Loom does not use OpenCode's HTTP session, permission, abort or event APIs.
2. **HTTP is used read-only to list MCP servers**, replacing the `opencode mcp list` parsing from D-015. `OpencodeCapabilityClient` sends only `GET /api/mcp` to a Loom-owned `opencode serve --stdio`:
   - OpenCode 2.x only. `opencode --version` is checked first, so a 1.x server is never started, then `/api/info` is checked. On any failure, `AgentCapabilityProbe` falls back to the CLI probe. Capabilities are best-effort and never block a run.
   - Loopback only (a non-loopback URL is refused), with a random per-run password in `OPENCODE_PASSWORD` and `OPENCODE_SERVER_PASSWORD`, never logged. The server exits when Loom closes its stdin.
   - The first call per directory returns an empty list while OpenCode loads the config, so the client makes a warm-up call and waits 500 ms.
   - Commands still come from ACP. `GET /agent/capabilities` reports `source: "http"` when this path is used.
3. **OpenCode is the only agent in V1.** `Main` rejects any other `--agent-type`, and onboarding offers OpenCode only. A saved config for another agent sends the user back to onboarding. Claude Code, Codex and other ACP agents are deferred, not designed out: `AcpAgentBackend` stays generic.
4. **Revisit HTTP execution** if Loom needs a guarantee ACP cannot give (such as reattaching sessions after an engine crash) and OpenCode publishes a stable, versioned API.

**Alternatives**
- **Keep ACP only.** No migration cost, but keeps the CLI parsing.
- **Replace ACP with HTTP** (the proposal). Best fit for runtime ownership. Takes on a moving API, puts event reconciliation in Loom and drops Claude Code and Codex. Rejected for V1.
- **Both transports for execution.** Two adapters for one agent, with double the scenario tests, for no gain on today's run path. Rejected.

**Consequences**
- V1 is OpenCode-only. Claude Code and Codex stay deferred (D-015 already noted they were unverified).
- An OpenCode upgrade can only degrade capability discovery to the CLI probe, not break runs. A real-server test (`OpencodeCapabilityClientIntegrationBVT`, gated on `LOOM_INTEGRATION_OPENCODE`) shows a break first.
- Each engine run spawns a second, short-lived OpenCode process with a port and a password.

---

## D-017 — Sessions belong to their workflow

**Status:** Accepted
**Related:** D-004, D-007, D-013

**Context**
A workspace has workflows, and running a workflow gives a session. Users think at the workflow level. The dashboard listed bare sessions by id, its "View all" link did nothing, a deleted workflow left its sessions behind, and history grew without limit. "Session #N" was computed by counting in the app, so it would renumber after any delete.

**Decision**
1. **The workflow is the unit.** The dashboard lists recent workflows (last run first), not sessions. "View all" opens the Workflows page, where each workflow has its sessions listed under it as history. Sessions whose workflow was deleted earlier (`workflow_definition_id` null) appear under "Deleted workflow" and are removed by retention.
2. **A workflow belongs to one workspace, and deleting it deletes its sessions.** Duplicating a workflow into another workspace makes an independent copy with a new id (the canvas and template apply already did). `POST /workspaces/{id}/workflows/{workflowId}` answers 409 for a workflow linked to another workspace, and sessions are bound to their workspace. `DELETE /workflows/{id}` removes the workflow with its sessions and executions. It answers 409 `conflict` while any of them is running (`WorkflowEngine.tryDeleteWorkflow` also stops new runs being admitted during the delete) and replies 200 with `{deletedSessions, keptKnowledge, leftover}`. Deleting a workspace deletes its workflows, sessions and knowledge (D-013). Workflows that were already shared by several workspaces are not split.
3. **Names and stable numbers.** `sessions.name` (nullable) is the user's name, set by `PATCH /sessions/{id}` (blank clears it) through its own `UPDATE`, not `SessionRepository.save`, because the engine saves whole `Session` objects it loaded earlier and would undo a rename made during a run. `sessions.number` is assigned by the engine when the session is created (`SessionRepository.saveNew`, next number in the workspace) and never changes. The app shows `name` or `Session #number` wherever a session is named. A migration numbers existing rows by start time.
4. **Retention.** `POST /sessions/prune {olderThanDays}` deletes sessions whose last activity (`completed_at`, else `started_at`) is older than the cutoff. `RUNNING` or engine-active sessions are never deleted. `StartupReconciler` fails a session the last engine left `RUNNING` and sets `completed_at` at startup, so it is pruned `N` days after the restart. The choice (off, 7, 14 or 30 days) is an app preference in `StorageService`. The app prunes when the setting changes (after a confirmation) and when the engine becomes reachable. The engine has no schedule or settings table.
5. **Git: all or nothing.** Every route that deletes sessions (one session, retention, a workflow, a workspace) takes a `SessionCleanup.Plan` before touching the database. The plan finds the session's whole footprint in the engine's repo: `loom/session-<id>`, any stray `loom/session-<id>-head-<ms>`, the node-preserve branches `loom/<executionId>-<nodeId>-<attempt>-<ms>`, the worktree directories and the `.branch` marker. It also finds which of those branches git does not consider merged into HEAD. Unmerged work may be the only copy of what the agents did (rule 4), so it blocks the delete: 409 `{"status":"unmerged","branches":[...]}` and nothing is deleted. The user confirms losing it and the app retries with `?discardUnmerged=true`; only then is it removed (`git branch -D`). Retention never discards: a session with unmerged work is skipped and counted in `keptSessions`, and the prune reply is `{deleted, keptKnowledge, keptSessions, leftover}`. The database rows go in one transaction, so they are deleted or not at all. `LocalServer.withSessionGit` binds the plan to the engine's repo root (`RepoSessionGit`). This replaces D-013's "branches are not cleaned up".
6. **Knowledge.** Knowledge is workspace-level (D-007, D-013) and feeds agent prompts, so it is not deleted with a session. Deleting a session stores its label in `workspace_knowledge.source_session_label` and clears `source_execution_id`. The Knowledge tab shows "<label> (deleted)" on those reports with a notice and a "Delete them" button (confirmed, one `DELETE /workspaces/{id}/knowledge/{knowledgeId}` per report). Delete and prune summaries also tell the user.

**Alternatives**
- **Keep sessions and only unlink them on workflow delete** (the old behaviour). Leaves history nobody can reach from a workflow. Rejected.
- **Show recent sessions on the dashboard.** Technically accurate but the user has to work out which workflow each belongs to. Rejected (LL-006).
- **Delete unmerged branches silently.** Would destroy the only copy of agent work. Rejected; the user confirms it (item 5).
- **Keep unmerged branches and delete the session anyway.** Leaves git state that nothing in the app points at. Rejected.
- **Retention setting in the engine.** Survives without the app but needs a settings table and a scheduler for one value. Rejected for now.
- **Keep computing the number in the app.** No schema change, but numbers shift after any delete. Rejected.

**Consequences**
- Git cannot take part in the database transaction, so git is cleaned after the commit. If a worktree or branch cannot be removed, the rows are already gone and the item is returned as `leftover` for the user to remove by hand. "No leftovers" holds when git cooperates.
- Only the engine's current repo is cleaned. Work left in another repo by an earlier `LOOM_REPO_ROOT` stays there.
- Rule 4 now has one exception: work the user has been shown and has agreed to discard.
- Pruning runs only at app start or on a settings change. An engine run on its own, or an app left open for weeks, does not prune.
- Numbers are not reused while newer sessions exist. If every session of a workspace is pruned, the next one is `#1` again.
- Workspace knowledge outlives deleted sessions, and until the user deletes it agents still receive it.

---

## D-018 — Agent definitions carry a persona, guardrails and a model; MCP, tools and skills are only suggested

**Status:** Accepted
**Related:** D-009, D-010, D-011

**Context**
The Library agent editor only had a name and a role description. Users asked for an Agent.md persona, guardrails, a model choice, duplication, and a picker for MCP servers, tools and skills.

**Decision**
1. **Persona.** `roleDescription` is the persona. The editor can fill it from an uploaded `Agent.md` (file read in the app, no new API).
2. **Guardrails.** `agent_definitions.guardrails` (free text: what the agent must not do and its scope) is added to the node prompt under `## Guardrails`. It is an instruction to the coding agent, not enforcement. The editor says so.
3. **Model.** `agent_definitions.model` (a model id, blank = the agent's default) is passed in `AgentSessionRequest.model`. `AcpAgentBackend` selects it through the agent's own ACP `model` config option (`session/set_config_option`) after `session/new`. If the agent offers no such option, or refuses the value, session creation fails with that message rather than running on another model. Loom holds no credentials and calls no model (D-009, D-011).
4. **Duplicate.** Client-side: the app creates a new agent from a copy ("Copy of <name>").
5. **MCP servers, tools and skills are suggested, not selected.** The editor asks the connected agent what it has (`GET /agent/capabilities`, D-015) and shows the MCP servers and commands as chips. The chosen names are stored in `agent_definitions.suggested_tools` (JSON array) and added to the prompt as "Suggested tools ... prefer these if available. These are suggestions, not restrictions." Loom still does not store, model or enforce MCP servers, tools or skills (D-010, D-011): the list is a prompt hint, a saved name the agent no longer reports stays visible, and the chips are empty when the agent reports nothing (capabilities are OpenCode-only in V1, D-016). Enforcement would need ACP to let Loom pass `mcpServers` per session and restrict tools.

**Consequences**
- Schema: three new nullable columns and three migrations. Templates create agents with both empty.
- The model field is free text; there is no list of the agent's models yet.
- Guardrails can be ignored by the coding agent. Real limits are the permission prompts (D-009).

---

## D-019 — Permission requests can be auto-approved per workflow, by blast radius

**Status:** Accepted
**Related:** D-009

**Context**
Every agent permission request waited for the operator. Read-only steps interrupt a run as much as commands do.

**Decision**
1. The workflow's `metadata.autoApprove` is `ask` (default), `read`, `write` or `commands`. Each level includes the ones before it. The Canvas toolbar sets it with the workflow's other edits; the setting is saved through `PUT /workflows/{id}`, which now also merges `metadata`.
2. `WorkflowEngine.run` reads it when a session starts, so an edit applies to the next session, not the running one. It reaches the agent in `AgentSessionRequest.autoApprove`.
3. `AcpAgentBackend` maps the ACP tool kind of a request to a level: read, search, think → `read`; edit, move, delete → `write`; execute, fetch → `commands`. Other or missing kinds always ask. A request is auto-approved only if the agent offers an "allow once" option, so a lasting grant never outlives the policy. A `write` request is also auto-approved only if it names at least one location and every named location, with symlinks resolved, is inside the session's worktree; otherwise it asks.
4. Requests that are not auto-approved work as before. The Canvas shows them, and the agent's output, in the bottom panel.
5. Every agent action is recorded, whatever its kind. Tool calls and results were already in the node transcript (`agent_executions.output`) and the output panel. Permission requests and their outcome (`allow`, `deny`, `expired`, `cancelled`, or `auto` with what was approved and its level) are now in both too, and the engine logs each tool call with its ACP kind. An auto-approved request is one `AGENT_PERMISSION_RESOLVED` event with `decision: "auto"` and a `description`; it never appears as pending.

**Consequences**
- The kind and the locations are reported by the agent; Loom cannot check that an `edit` is not really a command. `write` is bounded by the session worktree (enforced on the reported locations), `commands` is not. The log is what lets the operator check afterwards.
- The policy is per workflow, not per agent or per node.

---

## D-020 — Chain edges carry a format contract; a supervisor has a charter, a log and a hold on its decisions

**Status:** Accepted
**Related:** D-009, D-010, D-011, D-019

**Context**
Agents in a chain pass text to each other with no agreed shape, and a supervisor ran with nothing but its role text. Users asked for a format both sides know about, a check before the result moves on, a way to set what a supervisor supervises before a run, a check by workers before they answer, and a log the user can read, join and override.

**Decision**
1. **Contract (chain).** `WorkflowEdge.contract` is the format the edge's target expects its input in. `ChainExecutor.briefFor` tells the source ("Your result goes to X, which expects it in this format") and the target ("Your input comes from Y in this format") in a `## Hand-over` part of the prompt. The canvas sets it on the incoming edges of the edited agent; an agent that follows Start has none, as Start hands over the prompt.
2. **Format check (chain).** `WorkflowEdge.verifyContract` makes the source take one more turn, in the **same** agent session, before its session ends and the next agent starts: check the result against the format only, whether or not the content is right, and reply with the final result. The reply is the result that is handed on (the first answer if the reply is blank). The check is an agent turn, not a validator in Loom, so it is an instruction to the coding agent and can be ignored (D-009). An `ON_FAILURE` edge is not checked: it is followed only when there is no result.
3. **Charter (supervisor).** `metadata.supervisor` is `{scope, guardrails, privileges, verifyWorkers, reviewDecisions}`. Like `autoApprove` it is saved through `PUT /workflows/{id}` and read when a session starts. Scope and guardrails go into the supervisor's and the workers' prompts. `privileges` is an auto-approve level (D-019) that replaces the workflow's level for the workers. Guardrails are prompt text; what enforces them is the worker's check (below) and the user's ability to override, not Loom.
4. **Worker check.** With `verifyWorkers`, a worker takes a second turn in its session, before it answers the supervisor, to check its answer against the guardrails and the task and to reply with the final answer.
5. **Log, notes and override.** `SupervisorDesk` writes each decision, worker answer, user note and user answer to `session_messages` and announces it as `SUPERVISOR_MESSAGE`. `POST /sessions/{id}/messages` adds a user note, which the supervisor gets at the start of its next round. With `reviewDecisions` the supervisor's decision is held until `POST /sessions/{id}/decision/approve` or `/override` (which replaces `{done, dispatchTo, message}`). Cancelling the session releases the hold. Without the flag, decisions are logged but run at once, so there is nothing to override.
6. **Port change.** A backend session can now take several prompts. `AgentBackend.endSession` (default no-op) is called once after the last turn, and `AcpAgentBackend` cleans its per-session state there instead of at the end of each `sendPrompt`. `AgentNodeExecutor.executeNode` takes a `NodeBrief` (prompt note, follow-up check, auto-approve override); the shorter overloads pass `NodeBrief.NONE`.

**Consequences**
- Schema: new table `session_messages` (no migration needed). `workflow_edges` are stored in the workflow graph JSON, so the two new edge fields need none either.
- Every check costs one more agent turn per checked node, and a checked result is the check turn's reply, not the first answer.
- A user note reaches the supervisor only at the start of a round, not in the middle of one.
- Only one decision is held at a time per session. If the app is closed while it is held, the run waits until it is cancelled or the engine restarts.
