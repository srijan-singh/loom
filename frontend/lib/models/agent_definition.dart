class AgentDefinition {
  final String id;
  final String name;
  final String roleDescription;
  final int createdAt;
  final int updatedAt;

  const AgentDefinition({
    required this.id,
    required this.name,
    this.roleDescription = '',
    required this.createdAt,
    required this.updatedAt,
  });

  factory AgentDefinition.fromJson(Map<String, dynamic> json) {
    return AgentDefinition(
      id: json['id'] as String,
      name: json['name'] as String,
      roleDescription: json['roleDescription'] as String? ?? '',
      createdAt: (json['createdAt'] as num).toInt(),
      updatedAt: (json['updatedAt'] as num).toInt(),
    );
  }

  Map<String, dynamic> toJson() => {
    'id': id,
    'name': name,
    'roleDescription': roleDescription,
    'createdAt': createdAt,
    'updatedAt': updatedAt,
  };

  AgentDefinition copyWith({
    String? id,
    String? name,
    String? roleDescription,
    int? createdAt,
    int? updatedAt,
  }) => AgentDefinition(
    id: id ?? this.id,
    name: name ?? this.name,
    roleDescription: roleDescription ?? this.roleDescription,
    createdAt: createdAt ?? this.createdAt,
    updatedAt: updatedAt ?? this.updatedAt,
  );
}
