# Architecture

## Table of Contents

1. [System Overview](#1-system-overview)
2. [Guiding Principles](#2-guiding-principles)
3. [Component Breakdown](#3-component-breakdown)
4. [Java Module Structure](#4-java-module-structure)
5. [Data Models](#5-data-models)
6. [State Machines](#6-state-machines)
7. [Agent Execution Flow](#7-agent-execution-flow)
8. [SSE Event Stream](#8-sse-event-stream)
9. [Template Engine](#9-template-engine)
10. [Database Schema](#10-database-schema)
11. [UI Information Architecture](#11-ui-information-architecture)
12. [Build Order](#12-build-order)

---

## 1. System Overview

Loom is a human-centric desktop application for orchestrating and observing AI agents, and it keeps its data local. The Flutter shell manages the process lifecycle and renders the UI. All business logic runs inside a Java subprocess, which the Flutter layer communicates with over HTTP (REST + SSE). A single SQLite file on the user's machine provides persistence.

The Java server binds exclusively to the loopback interface (`127.0.0.1`). The listening port is chosen at startup and handed to the Flutter shell via stdout (or a shared environment variable), so Flutter always knows the exact ephemeral address. Each launch generates a per-launch secret token; Flutter includes this token on every REST request and SSE connection. The server rejects any request that omits a valid token, preventing other local processes from accessing these routes.

```text
┌─────────────────────────────────────────────────────────┐
│                    Desktop Application                  │
│                                                         │
│  ┌─────────────────┐         ┌─────────────────────┐    │
│  │   Flutter UI    │◄──SSE───│   Java Core Engine  │    │
│  │   (Shell/View)  │──REST──►│   (Subprocess)      │    │
│  └─────────────────┘         └──────────┬──────────┘    │
│                                         │               │
│                               ┌─────────▼──────────┐    │
│                               │   SQLite Database  │    │
│                               └────────────────────┘    │
└─────────────────────────────────────────────────────────┘
         │                              │
         │ ACP over stdio (runs, permissions, cancel)
         │ HTTP GET on loopback (read-only MCP list, D-016)
         ▼
   OpenCode  ───────►  its own tools / MCP servers
   (subprocess)        (GitHub/Figma/etc, owned by the agent)
```

The engine talks only to the coding agent, which it launches as a local subprocess. The agent owns the model credentials, its tools and its own MCP connections; Loom stores and passes none of them (D-010). Everything is **outbound only**. No inbound network access is required; no user data is sent to Loom's servers because there are none.

---

## 2. Guiding Principles

| # | Principle | Meaning |
|---|-----------|---------|
| 1 | **Human centric** | The person stays in control and can see what every agent is doing; permission requests are decided by the user |
| 2 | **Local first** | No user data is sent to Loom-operated servers; the configured coding agent (and the MCP servers it uses) may receive workspace context and agent prompts |
| 3 | **Bring your own AI** | Model credentials, tools, MCP servers and skills live in the coding agent; Loom never sees them (D-010, D-011) |
| 4 | **Modular agents** | One agent, one role, one job |
| 5 | **Audit everything** | Every execution is fully traceable |
| 6 | **Simple substrate** | No magic — all wiring is explicit |

---

## 3. Component Breakdown

### Flutter (UI Layer)

**Responsibilities**
- Render UI
- Manage Java subprocess lifecycle (start, stop, health)
- Subscribe to SSE stream for live execution updates
- Issue REST calls for all CRUD operations
- Manage local app state (navigation, selection)
- Package and ship cross-platform

**Does NOT**
- Contain business logic
- Talk to LLMs directly (the coding agent owns all model communication)
- Know about workflow internals

### Java Core Engine

**Responsibilities**
- All business logic
- Workflow orchestration
- Agent execution
- Coding-agent communication (via the `AgentBackend` port)
- Knowledge store management
- SSE event emission
- SQLite persistence

**Does NOT**
- Know about UI concerns
- Manage its own process lifecycle
- Handle app-level navigation

### SQLite

**Responsibilities**
- Persist all definitions (agents, workflows)
- Persist all session history
- Persist workspace knowledge
- Single file on the user's machine — trivially backed up

---

## 4. Java Module Structure

```text
com.loom
 ├── Main.java                    → Entry point, wires everything
 │
 ├── transport
 │    ├── LocalServer.java        → Javalin setup, port management
 │    ├── SSEManager.java         → Manages open SSE connections
 │    └── routes
 │         ├── AgentRoutes.java
 │         ├── WorkflowRoutes.java
 │         ├── SessionRoutes.java
 │         └── WorkspaceRoutes.java
 │
 ├── engine
 │    ├── WorkflowEngine.java     → Entry point: loads session/workflow, resolves plan,
 │    │                              branches to ChainExecutor or SupervisorExecutor;
 │    │                              owns runAsync/run/isActive and the active-session guard
 │    ├── StateManager.java       → In-memory + persisted node status tracking;
 │    │                              used by WorkflowEngine and all executors
 │    │
 │    ├── executor/               → One class per workflow execution strategy
 │    │    ├── ChainExecutor.java      → Topological node loop, activatedNodes tracking,
 │    │    │                             nodeContextMap, terminal status for CHAIN workflows
 │    │    └── SupervisorExecutor.java → Iteration loop, worker batch dispatch,
 │    │                                  supervisor response parsing, terminal status
 │    │                                  for SUPERVISOR workflows
 │    │
 │    ├── graph/                  → Graph validation and execution plan production
 │    │    ├── GraphResolver.java           → Validates workflow graph, topological sort,
 │    │    │                                  produces ExecutionPlan or SupervisorExecutionPlan
 │    │    ├── ExecutionPlan.java           → Ordered nodes + edge index for CHAIN execution
 │    │    ├── SupervisorExecutionPlan.java → Extends ExecutionPlan with supervisor topology:
 │    │    │                                  supervisorNode, workerNodes, dispatchEdges,
 │    │    │                                  reportBackEdges, maxIterations
 │    │    ├── SupervisorResponse.java      → Jackson DTO parsed from supervisor LLM output:
 │    │    │                                  {done, dispatchTo, message}
 │    │    └── InvalidWorkflowException.java → Typed exception thrown by GraphResolver
 │    │
 │    ├── node/                   → Single-node execution primitives
 │    │    └── NodeRunner.java         → QUEUED → RUNNING → COMPLETED / FAILED / TIMED_OUT
 │    │                                  status transitions, timeout enforcement, SSE node
 │    │                                  events; delegates execution to AgentNodeExecutor;
 │    │                                  used by ChainExecutor and SupervisorExecutor
 │    │
 │    └── agent/                  → Agent-level: execution port, event translation, reporting
 │         ├── AgentBackend.java       → Port interface: createSession / sendPrompt / abort /
 │         │                             persistExecution; AgentNodeExecutor is the only caller
 │         ├── AgentSessionRequest.java→ Immutable value: agentId,
 │         │                             worktreePath
 │         ├── AgentEventSubscriber.java → @FunctionalInterface; receives AgentBackendEvents
 │         ├── AgentBackendEvent.java  → Raw event emitted by any AgentBackend impl;
 │         │                             Type enum: TOKEN | TOOL_CALL | TOOL_RESULT |
 │         │                             PERMISSION_REQUEST | PERMISSION_RESOLVED |
 │         │                             SESSION_END_SUCCESS | SESSION_END_ERROR
 │         ├── AgentBackendException.java → Checked exception from createSession
 │         ├── PermissionDecision.java → ALLOW | DENY enum
 │         ├── PermissionStore.java    → Holds CompletableFuture<PermissionDecision> per
 │         │                             requestId; resolved by /sessions/:id/permissions
 │         │                             HTTP routes
 │         ├── EventTranslator.java    → Maps AgentBackendEvent → WorkflowEvent (SSE);
 │         │                             unknown types logged and dropped
 │         ├── AgentNodeExecutor.java  → Runs one node through the AgentBackend port: creates a
 │         │                             backend session, sends the prompt, translates events,
 │         │                             persists the execution, writes the report; abortNode()
 │         │                             aborts the running backend session on timeout
 │         ├── AcpAgentBackend.java    → AgentBackend over the Agent Client Protocol: drives an
 │         │                             ACP coding agent (OpenCode in V1) as a
 │         │                             subprocess; surfaces its permission requests
 │         ├── OpencodeCapabilityClient.java → GET-only client for a Loom-owned loopback
 │         │                             `opencode serve --stdio` (OpenCode 2.x): MCP server list
 │         ├── AgentConnection.java    → Owns the single long-lived AcpAgentBackend started at
 │         │                             boot; exposes its PermissionStore to SessionRoutes
 │         └── ReportWriter.java       → Persists agent output as WorkspaceKnowledge record
 │
 │         (test sources: MockAgentBackend — deterministic test double with
 │          setEventSequence / failOnSessionId / wasAborted hooks)
 │
 ├── engine/template
 │    ├── TemplateEngine.java     → assemble (unsaved workflow) and apply (agents + save + link)
 │    ├── TemplateLoader.java     → Loads the built-in templates (resources/templates/*.json)
 │    ├── WorkflowAssembler.java  → Builds nodes, edges and layout from a template + UserContext
 │    ├── TemplateCondition.java  → evaluate(UserContext); CapabilityCondition is the only kind
 │    └── TemplateDefinition, TemplateNode, TemplateEdge, ConditionalNode, UserContext
 │
 ├── engine/WorktreeManager.java  → git worktree operations via ProcessBuilder (create, commit,
 │                                  merge, preserve, remove)
 ├── engine/SessionWorkspaces.java → One worktree + branch per session; parallel workers branch
 │                                  from it and are merged back after each batch
 │
 ├── domain
 │    ├── AgentDefinition.java
 │    ├── WorkflowDefinition.java
 │    ├── WorkflowNode.java
 │    ├── WorkflowEdge.java
 │    ├── Workspace.java
 │    ├── Session.java
 │    └── AgentExecution.java          → carries backendSessionId + worktreePath for crash
 │                                       recovery
 │
 ├── storage
 │    ├── DatabaseManager.java    → SQLite connection, migrations
 │    └── repository
 │         ├── BaseRepository.java
 │         ├── AgentRepository.java
 │         ├── WorkflowRepository.java
 │         ├── SessionRepository.java
 │         └── WorkspaceRepository.java
 │
 └── events
      ├── WorkflowEvent.java      → Event model
      └── EventType.java          → Enum of all event types
```

---

## 5. Data Models

### WorkflowDefinition

The internal DTO for a workflow. The canvas serializes to this format; the engine reads it.

| Field | Type | Notes |
|-------|------|-------|
| `id` | string | |
| `name` | string | |
| `type` | enum | `CHAIN \| SUPERVISOR \| PARALLEL` |
| `createdBy` | enum | `TEMPLATE \| USER` |
| `nodes` | `Node[]` | See below |
| `edges` | `Edge[]` | See below |
| `metadata` | object | Arbitrary key-value store |

**Node fields:** `id`, `label`, `nodeType` (`SUPERVISOR \| WORKER \| START \| END`), `agentDefinitionId` (nullable), `position` `{x, y}`

**Edge fields:** `id`, `fromNodeId`, `toNodeId`, `condition` (`ON_SUCCESS \| ON_FAILURE \| ALWAYS`)

---

## 6. State Machines

### Session State Machine

Finished sessions can be deleted by retention (`POST /sessions/prune`, D-017). Only `RUNNING` sessions
are skipped; after an engine restart `StartupReconciler` has already turned those into `FAILED`.
A deleted session's branches, worktrees and branch marker are removed with it. Unmerged work blocks the delete until the user agrees to lose it (D-017).
Deleting a workflow deletes its sessions the same way (D-017).

```text
                    ┌─────────┐
                    │ CREATED │
                    └────┬────┘
                         │ run()
                    ┌────▼────┐
                    │ RUNNING │
                    └────┬────┘
          ┌──────────────┼──────────────┐
          │              │              │
     ┌────▼────┐   ┌─────▼─────┐   ┌────▼────┐
     │COMPLETED│   │  FAILED   │   │ PARTIAL │
     └─────────┘   └───────────┘   └─────────┘
```

`PARTIAL` indicates some agents completed successfully before a failure occurred.

### Agent Execution State Machine

```text
          ┌─────────┐
          │ WAITING │  ← dependencies not yet complete
          └────┬────┘
               │ dependencies resolved
          ┌────▼────┐
          │ QUEUED  │  ← ready to run, awaiting thread
          └────┬────┘
               │ thread assigned
          ┌────▼────┐
          │ RUNNING │
          └────┬────┘
     ┌─────────┼─────────┐
     │         │         │
┌────▼────┐ ┌──▼───┐ ┌───▼─────┐
│COMPLETED│ │FAILED│ │TIMED_OUT│
└────┬────┘ └──┬───┘ └───┬─────┘
     │         │         │
     └─────────▼─────────┘
          writes report
          to workspace
          then TERMINATED
```

---

## 7. Agent Execution Flow

The sequence through the `AgentBackend` port (see D-009):

```text
1. AgentNodeExecutor calls AgentBackend.createSession(AgentSessionRequest)
      └── Returns opaque backendSessionId
      └── AgentNodeExecutor remembers backendSessionId for abort-on-timeout

2. AgentNodeExecutor calls AgentBackend.sendPrompt(backendSessionId, prompt, subscriber)
      └── Blocks until backend stream ends
      └── AgentEventSubscriber receives events:
           ├── TOKEN              → EventTranslator → AGENT_TOKEN SSE
           ├── TOOL_CALL          → EventTranslator → AGENT_TOOL_CALL SSE
           ├── TOOL_RESULT        → EventTranslator → AGENT_TOOL_RESULT SSE
           ├── PERMISSION_REQUEST → EventTranslator → AGENT_PERMISSION_REQUEST SSE
           │                        PermissionStore.register(requestId) blocks agent thread
           │                        HTTP POST /sessions/:id/permissions/:requestId/allow|deny
           │                        resolves the CompletableFuture, unblocking the thread
           ├── PERMISSION_RESOLVED→ EventTranslator → AGENT_PERMISSION_RESOLVED SSE
           ├── SESSION_END_SUCCESS→ NodeRunner emits NODE_COMPLETED
           └── SESSION_END_ERROR  → NodeRunner emits NODE_FAILED

3. On timeout or interruption (NodeRunner → AgentNodeExecutor.abortNode):
      └── AgentBackend.abort(backendSessionId)   ← backend cleans up
      └── Future.cancel(true)                    ← thread is interrupted
      └── Emits NODE_FAILED with reason="timeout"

4. AgentBackend.persistExecution(backendSessionId, worktreePath)
      └── Stored in agent_executions.backend_session_id + worktree_path
      └── Enables crash recovery on restart

5. ReportWriter.write()
      └── Persists output as WorkspaceKnowledge record
      └── Emits AGENT_REPORT_WRITTEN SSE
```

---

## 8. SSE Event Stream

Flutter opens a single SSE connection and reacts to all events on it. Every significant engine action emits an event.

### Event Types

| Event | Source | Description |
|-------|--------|-------------|
| `SESSION_STARTED` | WorkflowEngine | A new session has begun |
| `SESSION_COMPLETED` | WorkflowEngine | Session finished successfully |
| `SESSION_FAILED` | WorkflowEngine | Session terminated with error |
| `NODE_WAITING` | StateManager | Node is blocked on dependencies |
| `NODE_QUEUED` | NodeRunner | Node activated and submitted to executor |
| `NODE_RUNNING` | NodeRunner | Node's agent has started |
| `NODE_COMPLETED` | NodeRunner | Node's agent finished successfully |
| `NODE_FAILED` | NodeRunner | Node's agent failed or timed out |
| `AGENT_TOKEN` | EventTranslator | Single streaming output token from the backend |
| `AGENT_TOOL_CALL` | EventTranslator | Backend is invoking a tool |
| `AGENT_TOOL_RESULT` | EventTranslator | Tool returned its result |
| `AGENT_PERMISSION_REQUEST` | EventTranslator | Backend requests user permission before proceeding |
| `AGENT_PERMISSION_RESOLVED` | EventTranslator | Permission decision (allow/deny) confirmed |
| `AGENT_REPORT_WRITTEN` | ReportWriter | Death report saved to workspace knowledge |
| `WORKFLOW_STATE_CHANGE` | WorkflowEngine | General workflow state update |

### Event Payload Shape

```text
eventType
sessionId
nodeId              (nullable)
agentExecutionId    (nullable)
timestamp
data                (event-specific payload)
```

---

## 9. Template Engine

Templates are JSON files in `resources/templates/` (`ux-designer.json`, `developer.json`). `TemplateEngine.assemble(templateId, userContext)` evaluates each conditional node against the user's context and returns an unsaved `WorkflowDefinition` in the same format as a user-built workflow. The client populates `UserContext` (`{"capabilities": ["GITHUB", "FIGMA"]}`) from `GET /agent/capabilities`, which queries the connected coding agent live and never persists the result (D-015; V1 supports **only OpenCode**. `AgentCapabilityProbe` reads MCP servers from `OpencodeCapabilityClient` when OpenCode 2.x is installed (`source: "http"`), otherwise from `opencode mcp list` (`cli`), and takes commands from ACP; see D-016).

### Assembly Steps

```text
1. Load template definition (JSON file)

2. Add the mandatory nodes and edges

3. For each conditional node whose condition passes (any of its capabilities in userContext)
      └── Add the node and its edges

4. Dedupe nodes and edges by id, give each edge an id

5. Lay out on the canvas grid (SUPERVISOR: supervisor on top, workers in a row, the rest below;
   CHAIN: left to right at y = 0)

6. Return WorkflowDefinition (type, createdBy = TEMPLATE, nodes without agentDefinitionId;
   role texts in metadata.agentRoles)
```

`apply` then creates an `AgentDefinition` per node (not START or END), saves the workflow and links it to the workspace, so it can run from the canvas straight away.

### Routes

`GET /agent/capabilities`, `GET /templates`, `GET /templates/{id}`, `POST /templates/{id}/assemble` (body: `UserContext`), `POST /templates/{id}/apply` (body: `{workspaceId, userContext}`, 201).

### Example: UX Designer Template

| Node | Condition |
|------|-----------|
| Supervisor | Always |
| ValidationAgent | Always |
| IssueReaderAgent | `GITHUB` or `JIRA` |
| DesignContextAgent | `FIGMA` or `CANVA` |

Edges run supervisor → each worker. `developer.json` is a fixed CHAIN: START → ImplementerAgent → ReviewerAgent → END.

---

## 10. Database Schema

```sql
agent_definitions
  id                TEXT PRIMARY KEY
  name              TEXT
  role_description  TEXT
  guardrails        TEXT
  suggested_tools   TEXT
  model             TEXT
  created_at        INTEGER
  updated_at        INTEGER

workflow_definitions
  id          TEXT PRIMARY KEY
  name        TEXT
  type        TEXT    -- CHAIN | SUPERVISOR | PARALLEL
  created_by  TEXT    -- TEMPLATE | USER
  graph       TEXT    -- full workflow JSON
  created_at  INTEGER
  updated_at  INTEGER

workspaces
  id          TEXT PRIMARY KEY
  name        TEXT
  description TEXT
  created_at  INTEGER

workspace_workflows
  workspace_id            TEXT    -- FK → workspaces(id) ON DELETE CASCADE
  workflow_definition_id  TEXT    -- FK → workflow_definitions(id) ON DELETE CASCADE
  PRIMARY KEY (workspace_id, workflow_definition_id)

sessions
  id                      TEXT PRIMARY KEY
  workspace_id            TEXT
  workflow_definition_id  TEXT
  status                  TEXT
  started_at              INTEGER
  completed_at            INTEGER
  branch                  TEXT    -- git branch holding the session's work; nullable
  name                    TEXT    -- user's name for the session; nullable (D-017)
  number                  INTEGER -- 1, 2, 3 ... per workspace, fixed at creation (D-017)

agent_executions
  id                    TEXT PRIMARY KEY
  session_id            TEXT
  node_id               TEXT
  agent_definition_id   TEXT
  status                TEXT
  input_context         TEXT    -- what was passed in
  output                TEXT    -- what the agent produced
  report                TEXT    -- death report markdown
  started_at            INTEGER
  completed_at          INTEGER
  backend_session_id    TEXT    -- opaque id from AgentBackend; nullable; for crash recovery
  worktree_path         TEXT    -- git worktree path for parallel nodes; nullable

workspace_knowledge
  id                    TEXT PRIMARY KEY
  workspace_id          TEXT
  source_execution_id   TEXT    -- cleared when its session is deleted (D-017)
  source_session_label  TEXT    -- name or "Session #N" of the deleted session; nullable (D-017)
  title                 TEXT
  content               TEXT    -- report content
  tags                  TEXT
  created_at            INTEGER
```

---

## 11. UI Information Architecture

```text
App
 ├── Onboarding (first launch only)
 │    ├── Welcome
 │    ├── Agent Detection
 │    └── Agent Test
 │
 ├── Home Dashboard
 │
 ├── Library
 │    └── Agent Definitions
 │
 ├── Workspaces
 │    ├── Workspace List
 │    └── Workspace Detail
 │         ├── Canvas  (workflow builder + live execution)
 │         ├── Sessions (history)
 │         └── Knowledge (reports browser)
 │
 └── Settings
      └── Coding Agent
```

### Canvas Live Execution — Node & Edge States

| Element | State | Visual |
|---------|-------|--------|
| Node | `WAITING` | Grey, dimmed |
| Node | `QUEUED` | Grey, solid border |
| Node | `RUNNING` | Blue/green, pulsing animated border |
| Node | `COMPLETED` | Green with checkmark |
| Node | `FAILED` | Red with ✗ |
| Edge | `INACTIVE` | Grey dashed |
| Edge | `ACTIVE` | Animated flowing dots, coloured |
| Edge | `COMPLETED` | Solid coloured line |

---

## 12. Build Order

| Weeks | Milestone |
|-------|-----------|
| 1–2 | Subprocess model + single agent call |
| 3–4 | Agent definition CRUD + single agent execution |
| 5–6 | Workflow engine (chain type only) |
| 7–8 | Supervisor workflow type |
| 9–10 | Flutter UI — library screens |
| 11–12 | Canvas + SSE live visualization |
| 13–14 | UX template + knowledge store |
| 15–16 | **AgentBackend spike** — ACP adapter wired through `AgentNodeExecutor`; obsolete LLM stack deleted |
| 17–18 | Polish, packaging, testing |
