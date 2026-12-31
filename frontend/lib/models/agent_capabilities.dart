enum CapabilitySource { cli, acp, unknown }

enum RequirementStatus { met, missing, unknown }

CapabilitySource _sourceFromString(String? s) => switch (s?.toLowerCase()) {
  'cli' => CapabilitySource.cli,
  'acp' => CapabilitySource.acp,
  _ => CapabilitySource.unknown,
};

class McpServerCapability {
  final String name;
  final String status;

  const McpServerCapability({required this.name, this.status = 'unknown'});

  factory McpServerCapability.fromJson(Map<String, dynamic> json) =>
      McpServerCapability(
        name: json['name'] as String? ?? '',
        status: json['status'] as String? ?? 'unknown',
      );
}

class CommandCapability {
  final String name;
  final String? description;

  const CommandCapability({required this.name, this.description});

  factory CommandCapability.fromJson(Map<String, dynamic> json) =>
      CommandCapability(
        name: json['name'] as String? ?? '',
        description: json['description'] as String?,
      );
}

class AgentCapabilities {
  final String agent;
  final CapabilitySource source;
  final List<McpServerCapability> mcpServers;
  final List<CommandCapability> commands;

  const AgentCapabilities({
    this.agent = 'unknown',
    this.source = CapabilitySource.unknown,
    this.mcpServers = const [],
    this.commands = const [],
  });

  bool get isUnknown => source == CapabilitySource.unknown;

  /// Uppercase/exact names from servers and commands for `UserContext.capabilities`.
  List<String> get capabilityNames => [
    for (final s in mcpServers)
      if (s.name.isNotEmpty) s.name,
    for (final c in commands)
      if (c.name.isNotEmpty) c.name,
  ];

  RequirementStatus checkRequirement(String requirement) {
    if (isUnknown) return RequirementStatus.unknown;
    final available = {
      for (final s in mcpServers) s.name.toLowerCase(),
      for (final c in commands) c.name.toLowerCase(),
    };
    final alternatives = requirement
        .split('|')
        .map((s) => s.trim().toLowerCase())
        .where((s) => s.isNotEmpty);
    return alternatives.any(available.contains)
        ? RequirementStatus.met
        : RequirementStatus.missing;
  }

  factory AgentCapabilities.fromJson(Map<String, dynamic> json) =>
      AgentCapabilities(
        agent: json['agent'] as String? ?? 'unknown',
        source: _sourceFromString(json['source'] as String?),
        mcpServers:
            (json['mcpServers'] as List<dynamic>?)
                ?.whereType<Map<String, dynamic>>()
                .map(McpServerCapability.fromJson)
                .toList() ??
            const [],
        commands:
            (json['commands'] as List<dynamic>?)
                ?.whereType<Map<String, dynamic>>()
                .map(CommandCapability.fromJson)
                .toList() ??
            const [],
      );
}
