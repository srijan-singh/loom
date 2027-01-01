import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/agent_capabilities.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/services/api_client.dart';

class AgentsNotifier extends AsyncNotifier<List<AgentDefinition>> {
  @override
  Future<List<AgentDefinition>> build() async {
    final client = ref.watch(apiClientProvider);
    final raw = await client.getAgents();
    return raw
        .map((e) => AgentDefinition.fromJson(e as Map<String, dynamic>))
        .toList();
  }

  Future<AgentDefinition> createAgent(AgentDefinition agent) async {
    final client = ref.read(apiClientProvider);
    final created = await client.createAgent(agent);
    ref.invalidateSelf();
    return created;
  }

  Future<AgentDefinition> updateAgent(String id, AgentDefinition agent) async {
    final client = ref.read(apiClientProvider);
    final updated = await client.updateAgent(id, agent);
    ref.invalidateSelf();
    return updated;
  }

  Future<void> deleteAgent(String id) async {
    final client = ref.read(apiClientProvider);
    await client.deleteAgent(id);
    ref.invalidateSelf();
  }
}

final agentsProvider =
    AsyncNotifierProvider<AgentsNotifier, List<AgentDefinition>>(
      AgentsNotifier.new,
    );

/// What the connected coding agent has installed, asked each time the editor opens.
final agentCapabilitiesProvider = FutureProvider.autoDispose<AgentCapabilities>(
  (ref) => ref.watch(apiClientProvider).getAgentCapabilities(),
);
