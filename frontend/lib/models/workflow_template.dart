class WorkflowTemplate {
  final String id;
  final String name;
  final String description;
  final String icon;
  final List<String> requiredCapabilities;
  final String workflowType;

  const WorkflowTemplate({
    required this.id,
    required this.name,
    this.description = '',
    this.icon = '',
    this.requiredCapabilities = const [],
    this.workflowType = 'CHAIN',
  });

  factory WorkflowTemplate.fromJson(Map<String, dynamic> json) =>
      WorkflowTemplate(
        id: json['id'] as String? ?? '',
        name: json['name'] as String? ?? '',
        description: json['description'] as String? ?? '',
        icon: json['icon'] as String? ?? '',
        requiredCapabilities:
            (json['requiredCapabilities'] as List<dynamic>?)
                ?.whereType<String>()
                .where((s) => s.trim().isNotEmpty)
                .toList() ??
            const [],
        workflowType: json['workflowType'] as String? ?? 'CHAIN',
      );
}
