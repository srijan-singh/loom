# Lessons Learned

A real-time journal of deviations, surprises, and course corrections. Updated whenever something diverges from [DECISIONS.md](DECISIONS.md), [ARCHITECTURE.md](ARCHITECTURE.md), or [ROADMAP.md](ROADMAP.md).

Each entry follows the format below so lessons are scannable and actionable.

---

## Entry format

```markdown
## LL-NNN — Short title

**Date:** YYYY-MM-DD
**Area:** Architecture | Decision | Roadmap | Process
**Related:** D-NNN or ARCHITECTURE.md#section or Iteration N

**What happened**
One paragraph describing the deviation or surprise.

**Why it happened**
Root cause — was it an assumption that proved wrong, an underestimate, a missing constraint?

**What changed**
What was updated (code, a decision entry, the roadmap, this document).

**Takeaway**
One sentence. The thing to remember next time.
```

---

<!-- Add new entries below, newest first -->

## LL-006 — Show users workflows, not sessions

**Date:** 2027-01-01
**Area:** Decision
**Related:** D-017

**What happened**
The dashboard listed the most recent sessions. It showed ids, and its "View all" link did nothing. Fixing that first meant naming and numbering sessions, a Sessions page and retention, and treating session deletion as its own feature. Only then did it become clear that deleting a workflow left its sessions behind with nothing to belong to.

**Why it happened**
A session is the thing the engine records for each run, so it was the first thing put on screen. Users think in a simpler model: a workspace has workflows, and running a workflow gives a session. A session on its own, without its workflow, is counter-intuitive.

**What changed**
D-017 now treats the workflow as the unit. The dashboard lists workflows, sessions appear only under their workflow, and deleting a workflow deletes its sessions with their git branches and worktrees (unmerged work only after the user agrees). What was first planned as separate decisions for sessions (names, numbers, retention) and for workflows is one decision.

**Takeaway**
Build the UI on the user's model (workspace, workflow, run), not the engine's records, and let ownership drive deletion.

---

## LL-005 — Build the execution loop yourself only until a mature runtime exists; then delegate

**Date:** 2026-12-14
**Area:** Architecture
**Related:** D-009, [issue #36](https://github.com/srijan-singh/loom/issues/36), ROADMAP.md Iteration 7

**What happened**
Loom shipped a hand-rolled agent execution loop inside `AgentRuntime`: LLM streaming via `OkHttpClient`, multi-turn tool-call continuation, permission gating, context assembly, follow-up turns, and conversation history management. By late 2026, two production-ready local agent runtimes had emerged — ACP (with a Java SDK) and opencode (with a minimal HTTP API) — that handle all of this. Loom now carries ~600 lines of execution-loop code that is strictly worse than what a dedicated runtime provides: it cannot run fully local open-weight models without a new provider class, it has no native permission UI, and every OpenAI API schema change requires a patch.

**Why it happened**
When the LLM layer was first designed (D-008), no mature local agent runtime existed. Building the loop in-house was the only viable option. The decision to replace it was not made at the time because "wait for the ecosystem to mature" is a hard call to make on a fixed timeline. The loop also accumulated tests that verified its internals (multi-turn tool-call continuation, gateway resolution), which created inertia: replacing the loop meant deleting tests, which feels like regression even when it is progress.

**What changed**
- `AgentBackend` port interface introduced (issue #36); `AgentNodeExecutor` runs every node through it and `NodeRunner` aborts the backend session on timeout.
- `MockAgentBackend` replaces `MockLLMProvider` for offline tests; test coverage no longer depends on the LLM internals.
- `EventTranslator` is the single mapping layer between raw backend events and Loom SSE events.
- The entire obsolete LLM stack (`LLMGateway`, `AgentRuntime`, `AgentRunner`, `OpenAICompatibleProvider`, `MockLLMProvider`, `ContextBuilder`, `LLMRequest`, `LLMResponse`, `LLMMessage`, `ProviderConfig`, `LLMRoutes`, `LLMConnectionRepository`) was deleted in Roadmap Iteration 7 once `AcpAgentBackend` was wired in.
- The port existed for a while with nothing in production calling it, so two wiring gaps went unnoticed: `NodeRunner` never registered backend sessions (abort-on-timeout was dead code), and `SessionRoutes` held a different `PermissionStore` from the backend's. Both were fixed when the executor was wired in. A port that only tests exercise is not yet verified.
- The schema was edited in place with no migration, since Loom is not yet in production. Local dev databases created earlier still contain `llm_connections`. Resetting the database deletes **all** data in it, not just `llm_connections`: workflow definitions, sessions and agent executions are removed too. Before resetting, copy the file named by `LOOM_DB_PATH` (default `./loom.db`) somewhere safe, then delete the original.

**Takeaway**
When you build a subsystem from scratch because the ecosystem has no mature option, write it behind a port (interface) from day one — not after the fact. When a mature library eventually covers the subsystem, swapping the implementation is a one-class change. Building it directly into the calling layer makes the swap a multi-week refactor that touches tests, documentation, and production wiring simultaneously.

---

## LL-004 — Per-provider implementations are an anti-pattern; use the unified OpenAI-compatible API

**Date:** 2026-10-14
**Area:** Architecture
**Related:** D-008 (since superseded by D-009; `OpenAICompatibleProvider` has been deleted)

**What happened**
The original LLM layer had two separate implementation classes — `ClaudeProvider` and `GPTProvider` — each hardcoding the provider's base URL, reading its own env vars (`ANTHROPIC_API_KEY` / `OPENAI_API_KEY`), and containing provider-specific parsing logic. Adding a third provider (e.g. a local model via Ollama) would have required a new class, a new env var, a new `LLM_PROVIDER` enum value, and a new factory branch. The pattern also prevented per-agent model selection and required a process restart to switch providers.

**Why it happened**
The initial implementation targeted two specific providers. The divergence between them felt like it justified separate classes, and there was no immediate need to support more than one provider simultaneously. The env-var-per-provider model was the path of least resistance.

**What changed**
Both classes were deleted. `OpenAICompatibleProvider` replaced them: a single `LLMGateway` implementation that accepts `baseUrl`, `apiKey`, and `model` via constructor injection and works with any endpoint that speaks the OpenAI Chat Completions API — which includes OpenAI, Anthropic (via compatibility layer), Ollama, llama.cpp, LM Studio, and most hosted providers. Provider selection became a data concern (a row in `llm_connections`) rather than a code concern.

**Takeaway**
Before writing a new provider class, check whether the target endpoint exposes an OpenAI-compatible API — if it does, adding a new `LLMConnection` row is sufficient and no code change is needed.

---


## LL-003 — WorkflowEngine grew beyond a single responsibility

**Date:** 2026-09-26
**Area:** Architecture
**Related:** ARCHITECTURE.md#4-java-module-structure

**What happened**
`WorkflowEngine` accumulated seven distinct responsibilities in a single 925-line class: async session guard, chain orchestration, supervisor orchestration, single-node execution with timeout (copy-pasted three times), supervisor response parsing, worker batch dispatch, and SSE broadcasting. The class was hard to navigate and the timeout/status pattern had no single owner.

**Why it happened**
The engine started small (chain only) and the supervisor execution path was added as a second private method alongside the first. Each new concern — worker dispatch, `parseSupervisorResponse`, `buildSupervisorContext` — was appended as another private method rather than evaluated as a separate responsibility. The class grew by accretion with no forcing function to split it.

**What changed**
`WorkflowEngine` is being split into four focused classes. `WorkflowEngine` becomes the entry point only (~80 lines). `ChainExecutor` owns the chain loop. `SupervisorExecutor` owns the supervisor loop and all its helpers. `NodeRunner` owns the single-node submit→timeout→status contract — eliminating the three duplicated blocks. `ARCHITECTURE.md §4` updated to reflect the new structure.

**Takeaway**
When a second execution mode is added to an orchestrator, extract a dedicated executor class for it immediately rather than appending private methods to the existing one.

## LL-002 — No code style enforcement led to structural drift across the codebase

**Date:** 2026-09-21
**Area:** Process
**Related:** `26064f9` (#25)

**What happened**
With no automated style or structural enforcement, the codebase had accumulated inconsistent formatting, redundant Lombok annotations (`@Getter + @Setter + @EqualsAndHashCode` instead of `@Data`), star imports, inline fully-qualified class names, and complexity violations. Fixing it required touching nearly every Java file in a single large PR.

**Why it happened**
Style conventions existed informally but were never enforced by the build. AI-generated code in particular defaulted to verbose Lombok patterns and FQCNs in method bodies. Without a failing build gate, violations accumulated silently.

**What changed**
Spotless (Google Java Format AOSP) and Checkstyle were added to the Gradle build. `CODE_STYLE.md` was written to document every enforced rule and its rationale. All existing violations were fixed. The build now fails on any new structural violation; formatting is auto-fixable via `./gradlew spotlessApply`.

**Takeaway**
Add Spotless and Checkstyle to the build from day one — retrofitting them onto an existing codebase costs a large, noisy PR with no functional value.

## LL-001 — Repository layer had no shared base, duplicating JDBC boilerplate eight times

**Date:** 2026-07-28
**Area:** Architecture
**Related:** `c6ab2eb` (#20), ARCHITECTURE.md#4-java-module-structure

**What happened**
Each of the eight repositories (`SkillRepository`, `AgentRepository`, `SessionRepository`, etc.) independently implemented `findById`, `findAll`, `delete`, and JSON serialisation helpers using copy-pasted JDBC code. A bug fix or signature change had to be applied to all eight files.

**Why it happened**
Repositories were built one at a time as domain models were added. The first repository established the pattern and each subsequent one copied it. No base class was introduced at the time because it wasn't yet obvious the pattern would repeat.

**What changed**
`BaseRepository<T>` was introduced, providing `findById`, `findAll`, `delete`, a shared `ObjectMapper`, and JSON helpers (`toJsonList` / `fromJsonList` / `toJsonMap` / `fromJsonMap`). All eight repositories were refactored to extend it. `initialSchema.sql` was extracted from `DatabaseManager` into `src/main/resources/db/schema/`.

**Takeaway**
As soon as the second repository is written, extract a `BaseRepository` — the duplication is obvious at that point and cheap to fix; waiting until eight copies exist makes it a large, risky refactor.