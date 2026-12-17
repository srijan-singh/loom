import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/services/api_client.dart';

/// The engine's coding-agent connection, or `null` when it runs without one.
final agentStatusProvider = FutureProvider.autoDispose<AgentStatus?>(
  (ref) => ref.watch(apiClientProvider).getAgentStatus(),
);
