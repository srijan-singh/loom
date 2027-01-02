-- Agent Definitions table
CREATE TABLE IF NOT EXISTS agent_definitions (
    id                  TEXT    PRIMARY KEY,
    name                TEXT    NOT NULL,
    role_description    TEXT,
    guardrails          TEXT,
    model               TEXT,
    suggested_tools     TEXT,
    created_at          INTEGER NOT NULL,
    updated_at          INTEGER NOT NULL
);

-- Workflow Definitions table
CREATE TABLE IF NOT EXISTS workflow_definitions (
    id         TEXT    PRIMARY KEY,
    name       TEXT,
    type       TEXT,
    created_by TEXT,
    graph      TEXT,
    created_at INTEGER,
    updated_at INTEGER,
    metadata   TEXT
);

-- Workspaces table
CREATE TABLE IF NOT EXISTS workspaces (
    id          TEXT    PRIMARY KEY,
    name        TEXT,
    description TEXT,
    created_at  INTEGER
);

-- Workspace Workflows join table
CREATE TABLE IF NOT EXISTS workspace_workflows (
    workspace_id            TEXT    REFERENCES workspaces(id),
    workflow_definition_id  TEXT    REFERENCES workflow_definitions(id),
    UNIQUE (workspace_id, workflow_definition_id)
);

-- Sessions table
CREATE TABLE IF NOT EXISTS sessions (
    id                     TEXT    PRIMARY KEY,
    workspace_id           TEXT    REFERENCES workspaces(id),
    workflow_definition_id TEXT    REFERENCES workflow_definitions(id),
    status                 TEXT,
    started_at             INTEGER,
    completed_at           INTEGER,
    branch                 TEXT,
    name                   TEXT,
    number                 INTEGER
);

-- Agent Executions table
CREATE TABLE IF NOT EXISTS agent_executions (
    id                  TEXT    PRIMARY KEY,
    session_id          TEXT    REFERENCES sessions(id),
    node_id             TEXT,
    agent_definition_id TEXT    REFERENCES agent_definitions(id),
    status              TEXT,
    input_context       TEXT,
    output              TEXT,
    report              TEXT,
    started_at          INTEGER NOT NULL,
    completed_at        INTEGER,
    backend_session_id  TEXT,
    worktree_path       TEXT
);

-- Workspace Knowledge table
CREATE TABLE IF NOT EXISTS workspace_knowledge (
    id                   TEXT    PRIMARY KEY,
    workspace_id         TEXT    REFERENCES workspaces(id),
    source_execution_id  TEXT    REFERENCES agent_executions(id),
    title                TEXT,
    content              TEXT,
    tags                 TEXT,
    created_at           INTEGER,
    source_session_label TEXT
);

-- Supervisor log: what the supervisor, its workers and the user said to each other
CREATE TABLE IF NOT EXISTS session_messages (
    id         TEXT    PRIMARY KEY,
    session_id TEXT    NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
    created_at INTEGER NOT NULL,
    sender     TEXT,
    recipient  TEXT,
    kind       TEXT,
    text       TEXT
);

