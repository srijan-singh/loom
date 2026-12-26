class Workspace {
  final String id;
  final String name;
  final String? description;
  final int createdAt;

  /// Only present on `GET /workspaces` entries.
  final int workflowCount;
  final int sessionCount;

  /// Epoch ms of the latest session activity (or creation); `GET /workspaces` only.
  final int? lastActiveAt;

  const Workspace({
    required this.id,
    required this.name,
    this.description,
    required this.createdAt,
    this.workflowCount = 0,
    this.sessionCount = 0,
    this.lastActiveAt,
  });

  factory Workspace.fromJson(Map<String, dynamic> json) => Workspace(
    id: json['id'] as String,
    name: json['name'] as String,
    description: json['description'] as String?,
    createdAt: (json['createdAt'] as num).toInt(),
    workflowCount: (json['workflowCount'] as num?)?.toInt() ?? 0,
    sessionCount: (json['sessionCount'] as num?)?.toInt() ?? 0,
    lastActiveAt: (json['lastActiveAt'] as num?)?.toInt(),
  );
}
