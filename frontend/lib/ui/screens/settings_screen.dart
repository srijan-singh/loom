import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/providers/agent_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/agent_detector.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/skeleton_loader.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class SettingsScreen extends ConsumerWidget {
  const SettingsScreen({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final colors = LoomColors.of(context);
    final config = ref.watch(storageServiceProvider).loadAgentConfig();
    final statusAsync = ref.watch(agentStatusProvider);

    final label = config == null
        ? null
        : knownAgents
            .where((a) => a.id == config.type)
            .map((a) => a.label)
            .firstOrNull;

    return Scaffold(
      backgroundColor: colors.bg,
      body: SingleChildScrollView(
        padding: const EdgeInsets.all(28),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              'Coding agent',
              style: TextStyle(
                fontSize: 18,
                fontWeight: FontWeight.w600,
                color: colors.ink,
              ),
            ),
            const SizedBox(height: 4),
            Text(
              'The agent Loom drives to run your workflow nodes.',
              style: TextStyle(fontSize: 13, color: colors.ink2),
            ),
            const SizedBox(height: 20),
            if (config == null)
              EmptyState(
                key: const ValueKey('settings-empty-state'),
                icon: Icons.cable_rounded,
                headline: 'No coding agent configured',
                body: 'Run onboarding to choose the agent Loom should drive.',
                colors: colors,
              )
            else
              Container(
                key: const ValueKey('settings-agent-card'),
                padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
                decoration: BoxDecoration(
                  color: colors.surface,
                  borderRadius: BorderRadius.circular(LoomRadius.card),
                  border: Border.all(color: colors.line),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      label ?? 'Custom agent',
                      style: TextStyle(
                        fontSize: 14,
                        fontWeight: FontWeight.w600,
                        color: colors.ink,
                      ),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      config.path,
                      style: TextStyle(fontSize: 12, color: colors.ink3),
                    ),
                    const SizedBox(height: 8),
                    statusAsync.when(
                      skipLoadingOnReload: true,
                      loading: () =>
                          const SkeletonListLoader(itemCount: 1, height: 18),
                      error: (e, _) => Text(
                        'Status unavailable: $e',
                        key: const ValueKey('settings-agent-status'),
                        style: TextStyle(fontSize: 12.5, color: colors.danger),
                      ),
                      data: (status) => Text(
                        _statusText(status),
                        key: const ValueKey('settings-agent-status'),
                        style: TextStyle(
                          fontSize: 12.5,
                          color: status?.state == AgentConnectionState.failed
                              ? colors.danger
                              : colors.ink2,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
          ],
        ),
      ),
    );
  }

  static String _statusText(AgentStatus? status) {
    if (status == null) return 'Engine started without a coding agent.';
    return switch (status.state) {
      AgentConnectionState.connected =>
        'Connected${status.version != null ? ' · ${status.version}' : ''}',
      AgentConnectionState.failed =>
        'Connection failed${status.error != null ? ': ${status.error}' : ''}',
      AgentConnectionState.connecting => 'Connecting…',
    };
  }
}
