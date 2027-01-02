enum NodeType { start, worker, end, supervisor, decision, unknown }

NodeType _nodeTypeFromString(String? s) => switch (s?.toUpperCase()) {
  'START' => NodeType.start,
  'WORKER' => NodeType.worker,
  'END' => NodeType.end,
  'SUPERVISOR' => NodeType.supervisor,
  'DECISION' => NodeType.decision,
  _ => NodeType.unknown,
};

String _nodeTypeToString(NodeType t) => switch (t) {
  NodeType.start => 'START',
  NodeType.worker => 'WORKER',
  NodeType.end => 'END',
  NodeType.supervisor => 'SUPERVISOR',
  NodeType.decision => 'DECISION',
  NodeType.unknown => 'UNKNOWN',
};

enum EdgeCondition { always, onSuccess, onFailure, unknown }

EdgeCondition _edgeConditionFromString(String? s) => switch (s?.toUpperCase()) {
  'ALWAYS' => EdgeCondition.always,
  'ON_SUCCESS' => EdgeCondition.onSuccess,
  'ON_FAILURE' => EdgeCondition.onFailure,
  _ => EdgeCondition.always,
};

String _edgeConditionToString(EdgeCondition c) => switch (c) {
  EdgeCondition.always => 'ALWAYS',
  EdgeCondition.onSuccess => 'ON_SUCCESS',
  EdgeCondition.onFailure => 'ON_FAILURE',
  EdgeCondition.unknown => 'ALWAYS',
};

enum AgentExecutionStatus { waiting, queued, running, completed, failed }

class WorkflowNode {
  final String id;
  final String label;
  final NodeType nodeType;
  final String? agentDefinitionId;
  final double positionX;
  final double positionY;

  const WorkflowNode({
    required this.id,
    required this.label,
    required this.nodeType,
    this.agentDefinitionId,
    this.positionX = 0,
    this.positionY = 0,
  });

  factory WorkflowNode.fromJson(Map<String, dynamic> json) => WorkflowNode(
    id: json['id'] as String? ?? '',
    label: json['label'] as String? ?? '',
    nodeType: _nodeTypeFromString(json['nodeType'] as String?),
    agentDefinitionId: json['agentDefinitionId'] as String?,
    positionX: (json['positionX'] as num?)?.toDouble() ?? 0,
    positionY: (json['positionY'] as num?)?.toDouble() ?? 0,
  );

  Map<String, dynamic> toJson() => {
    'id': id,
    'label': label,
    'nodeType': _nodeTypeToString(nodeType),
    if (agentDefinitionId != null) 'agentDefinitionId': agentDefinitionId,
    'positionX': positionX,
    'positionY': positionY,
  };
}

class WorkflowEdge {
  final String id;
  final String fromNodeId;
  final String toNodeId;
  final EdgeCondition condition;

  /// The format the target expects its input in; the source is told to
  /// produce it.
  final String? contract;

  /// Whether the source checks its result against [contract] before its
  /// session ends.
  final bool verifyContract;

  const WorkflowEdge({
    required this.id,
    required this.fromNodeId,
    required this.toNodeId,
    this.condition = EdgeCondition.always,
    this.contract,
    this.verifyContract = false,
  });

  factory WorkflowEdge.fromJson(Map<String, dynamic> json) => WorkflowEdge(
    id: json['id'] as String? ?? '',
    fromNodeId: json['fromNodeId'] as String? ?? '',
    toNodeId: json['toNodeId'] as String? ?? '',
    condition: _edgeConditionFromString(json['condition'] as String?),
    contract: json['contract'] as String?,
    verifyContract: json['verifyContract'] as bool? ?? false,
  );

  Map<String, dynamic> toJson() => {
    'id': id,
    'fromNodeId': fromNodeId,
    'toNodeId': toNodeId,
    'condition': _edgeConditionToString(condition),
    'contract': contract,
    'verifyContract': verifyContract,
  };
}

class WorkflowDefinition {
  final String id;
  final String name;
  final String type;
  final String? createdBy;
  final List<WorkflowNode> nodes;
  final List<WorkflowEdge> edges;
  final int createdAt;
  final int updatedAt;
  final Map<String, dynamic>? metadata;

  const WorkflowDefinition({
    required this.id,
    required this.name,
    this.type = 'CHAIN',
    this.createdBy,
    this.nodes = const [],
    this.edges = const [],
    this.createdAt = 0,
    this.updatedAt = 0,
    this.metadata,
  });

  factory WorkflowDefinition.fromJson(Map<String, dynamic> json) =>
      WorkflowDefinition(
        id: json['id'] as String? ?? '',
        name: json['name'] as String? ?? '',
        type: json['type'] as String? ?? 'CHAIN',
        createdBy: json['createdBy'] as String?,
        nodes:
            (json['nodes'] as List<dynamic>?)
                ?.map((e) => WorkflowNode.fromJson(e as Map<String, dynamic>))
                .toList() ??
            const [],
        edges:
            (json['edges'] as List<dynamic>?)
                ?.map((e) => WorkflowEdge.fromJson(e as Map<String, dynamic>))
                .toList() ??
            const [],
        createdAt: (json['createdAt'] as num?)?.toInt() ?? 0,
        updatedAt: (json['updatedAt'] as num?)?.toInt() ?? 0,
        metadata: json['metadata'] as Map<String, dynamic>?,
      );

  Map<String, dynamic> toJson() => {
    'id': id,
    'name': name,
    'type': type,
    if (createdBy != null) 'createdBy': createdBy,
    'nodes': nodes.map((n) => n.toJson()).toList(),
    'edges': edges.map((e) => e.toJson()).toList(),
    'createdAt': createdAt,
    'updatedAt': updatedAt,
    if (metadata != null) 'metadata': metadata,
  };

  WorkflowDefinition copyWith({
    String? id,
    String? name,
    String? type,
    String? createdBy,
    List<WorkflowNode>? nodes,
    List<WorkflowEdge>? edges,
    int? createdAt,
    int? updatedAt,
    Map<String, dynamic>? metadata,
  }) => WorkflowDefinition(
    id: id ?? this.id,
    name: name ?? this.name,
    type: type ?? this.type,
    createdBy: createdBy ?? this.createdBy,
    nodes: nodes ?? this.nodes,
    edges: edges ?? this.edges,
    createdAt: createdAt ?? this.createdAt,
    updatedAt: updatedAt ?? this.updatedAt,
    metadata: metadata ?? this.metadata,
  );
}
