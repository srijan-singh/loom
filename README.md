# loom

[![Ask DeepWiki](https://deepwiki.com/badge.svg)](https://deepwiki.com/srijan-singh/loom)

> [!NOTE]
> **Exploring the architecture?** Browse the complete codebase index and query docs on [DeepWiki](https://deepwiki.com/srijan-singh/loom).

A human centric application for building and running your own AI agent workforce. Assemble agents into supervisor/worker workflows on a visual canvas and watch them execute in real time.

Most AI tools today are either single-chatbot wrappers or opaque cloud platforms where you can't see what the agents are doing. loom puts people at the center. It's a desktop-native environment for orchestrating and observing a team of AI agents. You define workflow roles, and each one is a small, single-purpose worker with a name, a role description (its Agent.md persona, which can be uploaded), optional guardrails and an optional model (D-018). loom runs them through the coding agent you already use (OpenCode, Claude Code, Codex, etc.) over the Agent Client Protocol (ACP). That agent keeps its own model credentials, tools, MCP servers and skills.

You assemble roles into workflows on a visual canvas, as chains (which can branch and join; their nodes run one at a time, in dependency order) or supervisor/worker trees (whose workers run in parallel). When you run a workflow, you watch it execute in real time. Nodes pulse as agents run, edges animate as work moves between them, and a live output panel streams each agent's reasoning and tool calls token by token. In a chain you can agree the format an agent hands over (and have it checked before the next agent starts); a supervisor has rules you set before the run, a log you can read, add notes to, and override. When an agent needs permission to act, you decide whether to allow or deny it. When an agent finishes, it writes a structured report to a workspace knowledge store, so later agents (and you) can build on what came before.

You stay in control at every step, and everything about a run is visible and traceable. Your workflows, sessions and reports are stored locally in SQLite on your machine. Sessions can be renamed, and Settings can delete old ones automatically (1 week, 2 weeks or 1 month).

Templates give you a starting workflow. Pick a built-in one (UX Designer, Developer) from a workspace's Canvas ("Load Template"), and loom checks your connected coding agent's live capabilities (`GET /agent/capabilities`) to show which requirements are met, missing, or unknown before assembling and saving a new workflow (`POST /templates/{id}/apply`). Capability discovery is read-only: for OpenCode 2.x, loom starts a short-lived loopback `opencode serve` and reads its MCP server list over HTTP (`source: "http"`); otherwise it falls back to `opencode mcp list` and ACP commands (D-016).
