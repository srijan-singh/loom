import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/services/api_client.dart';

/// How often the agent status is re-read while something watches it.
const agentStatusPollInterval = Duration(seconds: 3);

/// The engine's coding-agent connection, or `null` when it runs without one.
///
/// Re-polled while watched, so a connecting agent turns connected, and an
/// agent that exits turns failed, without leaving the screen.
///
/// The next poll is scheduled once the current request has settled, so a slow
/// response is never invalidated while it is still in flight.
final agentStatusProvider =
    FutureProvider.autoDispose<AgentStatus?>((ref) async {
  Timer? timer;
  var disposed = false;
  ref.onDispose(() {
    disposed = true;
    timer?.cancel();
  });
  try {
    return await ref.watch(apiClientProvider).getAgentStatus();
  } finally {
    if (!disposed) {
      timer = Timer(agentStatusPollInterval, ref.invalidateSelf);
    }
  }
});
