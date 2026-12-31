/// The coding agent Loom drives, chosen during onboarding.
class AgentConfig {
  /// Agent id. Loom V1 supports `opencode` only (D-016).
  final String type;

  /// Absolute path (or bare command name) of the agent executable.
  final String path;

  const AgentConfig({required this.type, required this.path});

  @override
  bool operator ==(Object other) =>
      other is AgentConfig && other.type == type && other.path == path;

  @override
  int get hashCode => Object.hash(type, path);
}
