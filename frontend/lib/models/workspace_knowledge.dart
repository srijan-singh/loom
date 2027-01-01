class WorkspaceKnowledge {
  final String id;
  final String workspaceId;
  final String title;
  final String content;
  final int createdAt;

  /// The agent and session that wrote the report; null when that execution is gone.
  final String? agentDefinitionId;
  final String? sessionId;

  /// What the session that wrote it was called, once that session was deleted.
  final String? removedSession;

  const WorkspaceKnowledge({
    required this.id,
    required this.workspaceId,
    required this.title,
    required this.content,
    required this.createdAt,
    this.agentDefinitionId,
    this.sessionId,
    this.removedSession,
  });

  factory WorkspaceKnowledge.fromJson(Map<String, dynamic> json) =>
      WorkspaceKnowledge(
        id: json['id'] as String,
        workspaceId: json['workspaceId'] as String,
        title: json['title'] as String? ?? '',
        content: json['content'] as String? ?? '',
        createdAt: (json['createdAt'] as num).toInt(),
        agentDefinitionId: json['agentDefinitionId'] as String?,
        sessionId: json['sessionId'] as String?,
        removedSession: json['removedSession'] as String?,
      );
}
