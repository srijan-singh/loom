class AgentDefinition {
  final String id;
  final String name;
  final String roleDescription;

  /// Prompt-level limits and scope. The engine adds them to the prompt; it does
  /// not enforce them (D-018).
  final String guardrails;

  /// Model id to select on the coding agent; empty means the agent's default.
  final String model;

  /// Names of MCP servers, tools and skills suggested in the prompt; not
  /// enforced (D-018).
  final List<String> suggestedTools;
  final int createdAt;
  final int updatedAt;

  const AgentDefinition({
    required this.id,
    required this.name,
    this.roleDescription = '',
    this.guardrails = '',
    this.model = '',
    this.suggestedTools = const [],
    required this.createdAt,
    required this.updatedAt,
  });

  factory AgentDefinition.fromJson(Map<String, dynamic> json) {
    return AgentDefinition(
      id: json['id'] as String,
      name: json['name'] as String,
      roleDescription: json['roleDescription'] as String? ?? '',
      guardrails: json['guardrails'] as String? ?? '',
      model: json['model'] as String? ?? '',
      suggestedTools:
          (json['suggestedTools'] as List<dynamic>?)?.cast<String>() ??
          const [],
      createdAt: (json['createdAt'] as num).toInt(),
      updatedAt: (json['updatedAt'] as num).toInt(),
    );
  }

  Map<String, dynamic> toJson() => {
    'id': id,
    'name': name,
    'roleDescription': roleDescription,
    'guardrails': guardrails,
    'model': model,
    'suggestedTools': suggestedTools,
    'createdAt': createdAt,
    'updatedAt': updatedAt,
  };

  AgentDefinition copyWith({
    String? id,
    String? name,
    String? roleDescription,
    String? guardrails,
    String? model,
    List<String>? suggestedTools,
    int? createdAt,
    int? updatedAt,
  }) => AgentDefinition(
    id: id ?? this.id,
    name: name ?? this.name,
    roleDescription: roleDescription ?? this.roleDescription,
    guardrails: guardrails ?? this.guardrails,
    model: model ?? this.model,
    suggestedTools: suggestedTools ?? this.suggestedTools,
    createdAt: createdAt ?? this.createdAt,
    updatedAt: updatedAt ?? this.updatedAt,
  );
}
